package baton.proc;

import baton.proc.ProcessResult.Outcome;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Общий запускатель внешних команд. Всегда подтверждает остановку всего дерева процессов:
 * быстрый выход родителя не считается подтверждением остановки потомков.
 */
public class ProcessRunner {

    private static final int MAX_CAPTURE = 256 * 1024;
    private static final long POLL_MS = 20;

    private final TreeKiller killer;
    private final Duration confirmTimeout;
    private final LongSupplier clock;
    private final java.util.Map<String, String> environment;

    public ProcessRunner() {
        this(TreeKiller.platform(), Duration.ofSeconds(10));
    }

    public ProcessRunner(TreeKiller killer, Duration confirmTimeout) {
        this(killer, confirmTimeout, System::nanoTime);
    }

    /** Часы подменяются только в испытаниях. */
    ProcessRunner(TreeKiller killer, Duration confirmTimeout, LongSupplier clock) {
        this(killer, confirmTimeout, clock, java.util.Map.of());
    }

    /** Дополнительные переменные окружения дочерних процессов (например, PATH в испытаниях). */
    public ProcessRunner(TreeKiller killer, Duration confirmTimeout, java.util.Map<String, String> environment) {
        this(killer, confirmTimeout, System::nanoTime, environment);
    }

    private ProcessRunner(TreeKiller killer, Duration confirmTimeout, LongSupplier clock,
                          java.util.Map<String, String> environment) {
        this.killer = killer;
        this.confirmTimeout = confirmTimeout;
        this.clock = clock;
        this.environment = java.util.Map.copyOf(environment);
    }

    /** Выход после срока не считается успешным, даже если код 0. */
    static Outcome settle(Outcome loopOutcome, long elapsedNanos, long timeoutNanos) {
        return loopOutcome == Outcome.EXITED && elapsedNanos > timeoutNanos ? Outcome.TIMED_OUT : loopOutcome;
    }

    public ProcessResult run(ProcessRequest req, CancelToken cancel) {
        return run(req, cancel, null);
    }

    /** Как {@link #run(ProcessRequest, CancelToken)}, дополнительно сохраняя оба потока целиком в файлы. */
    public ProcessResult run(ProcessRequest req, CancelToken cancel, OutputCapture capture) {
        if (cancel != null && cancel.isCancelled()) {
            return new ProcessResult(Outcome.CANCELLED, -1, "", "", true, List.of(), "отмена до запуска процесса");
        }
        long timeoutNanos;
        try {
            if (req.timeout() == null || req.timeout().isZero() || req.timeout().isNegative()) {
                throw new ArithmeticException("не задан");
            }
            timeoutNanos = req.timeout().toNanos();
        } catch (ArithmeticException e) {
            return new ProcessResult(Outcome.START_FAILED, -1, "", "", true, List.of(),
                    "некорректный таймаут: " + req.timeout() + "; процесс не запущен");
        }
        Process process;
        Instant launchedAt = Instant.now().minusMillis(50);
        try {
            List<String> command = new ArrayList<>();
            command.add(req.executable());
            command.addAll(req.args());
            ProcessBuilder builder = new ProcessBuilder(command).directory(req.workDir().toFile());
            builder.environment().putAll(environment);
            process = builder.start();
        } catch (IOException | RuntimeException e) {
            return new ProcessResult(Outcome.START_FAILED, -1, "", "", true, List.of(),
                    "не удалось запустить: " + e.getMessage());
        }

        Set<ProcessHandle> tracked = ConcurrentHashMap.newKeySet();
        tracked.add(process.toHandle());
        Instant launched = launchedAt;
        Capture out = new Capture(tee(process.getInputStream(), capture == null ? null : capture.stdoutFile(),
                capture == null ? null : capture::stdoutFailed));
        Capture err = new Capture(tee(process.getErrorStream(), capture == null ? null : capture.stderrFile(),
                capture == null ? null : capture::stderrFailed));
        Thread outThread = null;
        Thread errThread = null;

        Outcome outcome;
        String failure = "";
        long start = clock.getAsLong();
        try {
            outThread = Thread.ofVirtual().start(out);
            errThread = Thread.ofVirtual().start(err);
            feed(process.getOutputStream(), req.stdin());
            while (true) {
                if (process.waitFor(POLL_MS, TimeUnit.MILLISECONDS)) {
                    outcome = Outcome.EXITED;
                    break;
                }
                track(tracked, process, launched, null);
                if (cancel != null && cancel.isCancelled()) {
                    outcome = Outcome.CANCELLED;
                    break;
                }
                if (clock.getAsLong() - start >= timeoutNanos) {
                    outcome = Outcome.TIMED_OUT;
                    break;
                }
            }
            outcome = settle(outcome, clock.getAsLong() - start, timeoutNanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            outcome = Outcome.CANCELLED;
        } catch (RuntimeException e) {
            outcome = Outcome.ERROR;
            failure = "сбой во время ожидания процесса: " + e;
        }

        track(tracked, process, launched, Instant.now());
        List<ProcessHandle> survivors = alive(tracked);
        if (!survivors.isEmpty()) {
            try {
                killer.kill(survivors);
            } catch (RuntimeException e) {
                failure += " сбой остановки: " + e;
            }
        }

        long confirmDeadline = System.nanoTime() + confirmTimeout.toNanos();
        while (true) {
            for (ProcessHandle h : alive(tracked)) {
                h.descendants().forEach(tracked::add);
            }
            survivors = alive(tracked);
            if (survivors.isEmpty() || System.nanoTime() >= confirmDeadline) {
                break;
            }
            sleep();
        }
        boolean confirmed = survivors.isEmpty();
        join(outThread, confirmed ? 5000 : 500);
        join(errThread, confirmed ? 5000 : 500);

        int code = (outcome == Outcome.EXITED || outcome == Outcome.TIMED_OUT) && !process.isAlive()
                ? process.exitValue() : -1;
        List<Long> pids = survivors.stream().map(ProcessHandle::pid).toList();
        String detail = (failure.strip() + (confirmed ? "" : " не подтверждена остановка процессов: " + pids)).strip();
        return new ProcessResult(outcome, code, out.text(), err.text(), confirmed, pids, detail);
    }

    /**
     * Потомки запущенного процесса. Если процесс уже завершился, его PID мог быть выдан постороннему процессу,
     * поэтому берутся только процессы, начатые в окне между запуском и выходом родителя.
     */
    private static void track(Set<ProcessHandle> tracked, Process process, Instant launched, Instant exitedAt) {
        try {
            ProcessHandle handle = process.toHandle();
            if (handle.isAlive()) {
                handle.descendants().forEach(tracked::add);
            } else {
                Instant until = exitedAt != null ? exitedAt : Instant.now();
                handle.descendants()
                        .filter(d -> startedWithinRun(d.info().startInstant().orElse(null), launched, until))
                        .forEach(tracked::add);
            }
        } catch (RuntimeException ignored) {
            // моментальный снимок может не получиться; повторим на следующем шаге
        }
    }

    /** Процесс начат в окне прогона: не раньше запуска и не позже выхода родителя. */
    static boolean startedWithinRun(Instant start, Instant launched, Instant exited) {
        return start != null && !start.isBefore(launched) && !start.isAfter(exited);
    }

    private static List<ProcessHandle> alive(Set<ProcessHandle> tracked) {
        return tracked.stream().filter(ProcessHandle::isAlive).toList();
    }

    private static void feed(OutputStream stdin, String text) {
        Thread.ofVirtual().start(() -> {
            try (stdin) {
                if (text != null) {
                    stdin.write(text.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
                // процесс мог завершиться, не прочитав stdin
            }
        });
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void join(Thread t, long ms) {
        if (t == null) {
            return;
        }
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static InputStream tee(InputStream in, Path file, java.util.function.Consumer<String> failed) {
        if (file == null) {
            return in;
        }
        java.io.OutputStream sink;
        try {
            sink = java.nio.file.Files.newOutputStream(file);
        } catch (IOException | RuntimeException e) {
            failed.accept("файл захвата не открыт: " + e.getMessage());
            return in;
        }
        return new java.io.FilterInputStream(in) {
            private boolean broken;

            private void write(byte[] b, int off, int len) {
                if (broken || len <= 0) {
                    return;
                }
                try {
                    sink.write(b, off, len);
                } catch (IOException | RuntimeException e) {
                    broken = true;
                    failed.accept("запись прервана: " + e.getMessage());
                }
            }

            @Override
            public int read() throws IOException {
                int c = super.read();
                if (c >= 0) {
                    write(new byte[] {(byte) c}, 0, 1);
                }
                return c;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0) {
                    write(b, off, n);
                }
                return n;
            }

            @Override
            public void close() throws IOException {
                try {
                    sink.close();
                } catch (IOException | RuntimeException e) {
                    failed.accept("закрытие файла: " + e.getMessage());
                }
                super.close();
            }
        };
    }

    /** Читает поток целиком в UTF-8, сохраняя не более предела символов. */
    private static final class Capture implements Runnable {
        private final InputStream in;
        private final StringBuilder text = new StringBuilder();
        private boolean truncated;

        Capture(InputStream in) {
            this.in = in;
        }

        @Override
        public void run() {
            try (Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                char[] buf = new char[8192];
                int n;
                while ((n = r.read(buf)) >= 0) {
                    synchronized (this) {
                        int room = MAX_CAPTURE - text.length();
                        if (room > 0) {
                            text.append(buf, 0, Math.min(n, room));
                        }
                        truncated |= n > room;
                    }
                }
            } catch (IOException ignored) {
                // поток закрыт остановкой процесса
            }
        }

        synchronized String text() {
            return truncated ? text + "\n[вывод усечён]" : text.toString();
        }
    }
}
