package baton.proc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import baton.proc.ProcessResult.Outcome;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcessRunnerTest {

    @TempDir
    Path tmp;

    final ProcessRunner runner = new ProcessRunner();

    ProcessRequest req(Duration timeout, String stdin, String... mode) {
        return new ProcessRequest(ChildCommand.java(), ChildCommand.args(mode), tmp, stdin, timeout);
    }

    /** Процессы-«выжившие» запускаются вне TempDir: Windows не даёт удалить папку, пока процесс не освободил её. */
    java.nio.file.Path survivorDir;

    ProcessRequest survivorReq() {
        try {
            survivorDir = java.nio.file.Files.createTempDirectory("baton-survivor-");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return new ProcessRequest(ChildCommand.java(), ChildCommand.args("sleep", "60000"), survivorDir, null,
                Duration.ofSeconds(1));
    }

    @org.junit.jupiter.api.AfterEach
    void deleteSurvivorDir() {
        if (survivorDir != null) {
            TestFiles.deleteWithRetry(survivorDir);
        }
    }

    static long grandchildPid(ProcessResult r) {
        return r.stdout().lines().filter(l -> l.startsWith("grandchild="))
                .map(l -> Long.parseLong(l.substring("grandchild=".length()).trim()))
                .findFirst().orElseThrow();
    }

    static boolean alive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    @Test
    void normalExitCapturesOutputWorkdirAndArguments() throws Exception {
        ProcessResult r = runner.run(req(Duration.ofSeconds(30), null, "info", "one", "two words"), null);
        assertEquals(Outcome.EXITED, r.outcome());
        assertEquals(0, r.exitCode());
        assertTrue(r.terminationConfirmed());
        assertTrue(r.stdout().contains("cwd=" + tmp.toRealPath()) || r.stdout().contains("cwd=" + tmp),
                r.stdout());
        assertTrue(r.stdout().contains("args=one|two words"),
                r.stdout());
    }

    @Test
    void nonZeroExitCodeIsReported() {
        ProcessResult r = runner.run(req(Duration.ofSeconds(30), null, "exit", "7"), null);
        assertEquals(Outcome.EXITED, r.outcome());
        assertEquals(7, r.exitCode());
        assertTrue(r.stdout().contains("выход"));
    }

    @Test
    void stdinAndStdoutAndStderrUseUtf8() {
        ProcessResult r = runner.run(req(Duration.ofSeconds(30), "Привет, мир ✓", "echo"), null);
        assertEquals(0, r.exitCode());
        assertTrue(r.stdout().contains("stdin=Привет, мир ✓"), r.stdout());
        assertTrue(r.stderr().contains("ошибка-вывод"), r.stderr());
    }

    @Test
    void timeoutKillsWholeTreeAndConfirms() {
        ProcessResult r = runner.run(req(Duration.ofSeconds(3), null, "spawn", "sleep"), null);
        assertEquals(Outcome.TIMED_OUT, r.outcome());
        assertTrue(r.terminationConfirmed(), r.toString());
        assertFalse(alive(grandchildPid(r)), "потомок должен быть остановлен");
    }

    @Test
    void cancelKillsWholeTreeAndConfirms() throws Exception {
        CancelToken cancel = new CancelToken();
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(2500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            cancel.cancel();
        });
        ProcessResult r = runner.run(req(Duration.ofSeconds(60), null, "spawn", "sleep"), cancel);
        assertEquals(Outcome.CANCELLED, r.outcome());
        assertTrue(r.terminationConfirmed(), r.toString());
        assertFalse(alive(grandchildPid(r)));
    }

    @Test
    void quickParentExitDoesNotConfirmDescendantsAndTheyAreStopped() {
        ProcessRequest request = req(Duration.ofSeconds(30), null, "spawn", "exit");
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        ProcessResult r = windows ? runWithWindowsStopDiagnostics(request) : runner.run(request, null);
        assertEquals(Outcome.EXITED, r.outcome());
        assertEquals(0, r.exitCode());
        assertTrue(r.terminationConfirmed(), r.toString());
        assertFalse(alive(grandchildPid(r)), "живой потомок после выхода родителя должен быть остановлен");
    }

    private static ProcessResult runWithWindowsStopDiagnostics(ProcessRequest request) {
        var pids = new LinkedHashSet<Long>();
        var diagnostics = new ArrayList<String>();
        TreeKiller platform = TreeKiller.platform(diagnostics::add);
        ProcessRunner observed = new ProcessRunner(handles -> {
            for (ProcessHandle handle : handles) {
                pids.add(handle.pid());
                diagnostics.add(describeWindowsProcess("before-stop", handle));
            }
            try {
                platform.kill(handles);
            } finally {
                handles.forEach(handle -> diagnostics.add(describeWindowsProcess("after-stop", handle)));
            }
        }, Duration.ofSeconds(10));
        ProcessResult result = observed.run(request, null);
        diagnostics.forEach(line -> System.out.println("[windows-stop] " + line));
        result.stdout().lines().filter(line -> line.matches("(?:parent|grandchild)=\\d+")).forEach(line -> {
            System.out.println("[windows-stop] " + line);
            pids.add(Long.parseLong(line.substring(line.indexOf('=') + 1)));
        });
        System.out.printf("[windows-stop] confirmed=%s survivors=%s%n",
                result.terminationConfirmed(), result.survivors());
        pids.addAll(result.survivors());
        for (long pid : pids) {
            String state = ProcessHandle.of(pid).map(handle -> describeWindowsProcess("after-confirm", handle))
                    .orElse("after-confirm pid=" + pid + " absent");
            System.out.println("[windows-stop] " + state);
        }
        return result;
    }

    private static String describeWindowsProcess(String phase, ProcessHandle handle) {
        try {
            ProcessHandle.Info info = handle.info();
            return "%s pid=%d parent=%s image=%s start=%s alive=%s".formatted(phase, handle.pid(),
                    handle.parent().map(parent -> Long.toString(parent.pid())).orElse("?"),
                    info.command().map(command -> Path.of(command).getFileName().toString()).orElse("?"),
                    info.startInstant().map(Object::toString).orElse("?"), handle.isAlive());
        } catch (RuntimeException e) {
            return "%s pid=%d snapshot-unavailable=%s".formatted(phase, handle.pid(), e.getClass().getSimpleName());
        }
    }

    @Test
    void unconfirmedTerminationIsReportedWithSurvivors() {
        ProcessRunner lazy = new ProcessRunner(handles -> { }, Duration.ofMillis(600));
        ProcessResult r = lazy.run(survivorReq(), null);
        try {
            assertEquals(Outcome.TIMED_OUT, r.outcome());
            assertFalse(r.terminationConfirmed());
            assertFalse(r.survivors().isEmpty());
        } finally {
            for (long pid : r.survivors()) {
                ProcessHandle.of(pid).ifPresent(h -> {
                    h.destroyForcibly();
                    try {
                        h.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                        // ждём освобождения рабочей папки
                    }
                });
            }
        }
    }

    @Test
    void missingExecutableIsStartFailure() {
        ProcessResult r = runner.run(new ProcessRequest("нет-такой-программы-xyz", List.of(), tmp, null,
                Duration.ofSeconds(5)), null);
        assertEquals(Outcome.START_FAILED, r.outcome());
        assertTrue(r.terminationConfirmed());
    }

    @Test
    void missingWorkDirIsStartFailure() {
        ProcessResult r = runner.run(new ProcessRequest(ChildCommand.java(), ChildCommand.args("sleep", "1"),
                tmp.resolve("нет"), null, Duration.ofSeconds(5)), null);
        assertEquals(Outcome.START_FAILED, r.outcome());
    }

    // ---------- замечание 1: таймаут и остановка дерева ----------

    @Test
    void overflowingOrInvalidTimeoutIsRejectedBeforeLaunch() {
        Path marker = tmp.resolve("started.txt");
        for (Duration bad : new Duration[] {Duration.ofSeconds(Long.MAX_VALUE), Duration.ZERO,
                Duration.ofSeconds(-1), null}) {
            ProcessResult r = runner.run(new ProcessRequest(ChildCommand.java(),
                    ChildCommand.args("touch", marker.toString()), tmp, null, bad), null);
            assertEquals(Outcome.START_FAILED, r.outcome(), String.valueOf(bad));
            assertTrue(r.terminationConfirmed());
            assertTrue(r.detail().contains("таймаут"), r.detail());
        }
        assertFalse(java.nio.file.Files.exists(marker), "процесс не должен запускаться");
    }

    @Test
    void exitAfterDeadlineIsTimeoutEvenWithCodeZero() {
        assertEquals(Outcome.TIMED_OUT, ProcessRunner.settle(Outcome.EXITED, 2_000, 1_000));
        assertEquals(Outcome.EXITED, ProcessRunner.settle(Outcome.EXITED, 1_000, 1_000));
        assertEquals(Outcome.CANCELLED, ProcessRunner.settle(Outcome.CANCELLED, 5_000, 1_000));
        ProcessResult r = runner.run(new ProcessRequest(ChildCommand.java(), ChildCommand.args("exit", "0"), tmp,
                null, Duration.ofNanos(1)), null);
        assertEquals(Outcome.TIMED_OUT, r.outcome());
        assertTrue(r.terminationConfirmed());
    }

    @Test
    void exceptionAfterLaunchStopsWholeTreeAndIsReportedAsError() {
        long t0 = System.nanoTime();
        ProcessRunner failing = new ProcessRunner(TreeKiller.platform(), Duration.ofSeconds(10), () -> {
            if (System.nanoTime() - t0 > 3_000_000_000L) {
                throw new IllegalStateException("сбой часов");
            }
            return System.nanoTime();
        });
        ProcessResult r = failing.run(req(Duration.ofSeconds(60), null, "spawn", "sleep"), null);
        assertEquals(Outcome.ERROR, r.outcome());
        assertTrue(r.terminationConfirmed(), r.toString());
        assertTrue(r.detail().contains("сбой часов"), r.detail());
        assertFalse(alive(grandchildPid(r)));
    }

    @Test
    void failingKillerDoesNotEscapeAndLeavesUnconfirmed() {
        ProcessRunner broken = new ProcessRunner(handles -> {
            throw new IllegalStateException("taskkill недоступен");
        }, Duration.ofMillis(500));
        ProcessResult r = broken.run(survivorReq(), null);
        try {
            assertEquals(Outcome.TIMED_OUT, r.outcome());
            assertFalse(r.terminationConfirmed());
        } finally {
            killAndWait(r.survivors());
        }
    }

    @Test
    void intermediateProcessExitsWhileDescendantLivesAndParentIsStillRunning() {
        ProcessResult r = runner.run(req(Duration.ofSeconds(4), null, "chain", "sleep"), null);
        assertEquals(Outcome.TIMED_OUT, r.outcome());
        assertTrue(r.terminationConfirmed(), r.toString());
        assertFalse(alive(grandchildPid(r)), "потомок промежуточного процесса остановлен");
    }

    @Test
    void intermediateProcessExitsWhileDescendantLivesAndParentExitsToo() {
        ProcessResult r = runner.run(req(Duration.ofSeconds(30), null, "chain", "wait"), null);
        assertEquals(Outcome.EXITED, r.outcome());
        assertTrue(r.terminationConfirmed(), r.toString());
        assertFalse(alive(grandchildPid(r)), "потомок остановлен, хотя оба родителя уже вышли");
    }

    private static void killAndWait(List<Long> pids) {
        for (long pid : pids) {
            ProcessHandle.of(pid).ifPresent(h -> {
                h.destroyForcibly();
                try {
                    h.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // ждём освобождения рабочей папки
                }
            });
        }
    }

    @Test
    void alreadyCancelledTokenPreventsLaunch() {
        Path marker = tmp.resolve("started.txt");
        CancelToken cancelled = new CancelToken();
        cancelled.cancel();
        ProcessResult r = runner.run(new ProcessRequest(ChildCommand.java(),
                ChildCommand.args("touch", marker.toString()), tmp, null, Duration.ofSeconds(30)), cancelled);
        assertEquals(Outcome.CANCELLED, r.outcome());
        assertTrue(r.terminationConfirmed());
        assertFalse(java.nio.file.Files.exists(marker), "процесс не должен запускаться после отмены");
    }

    // ---------- очистка затрагивает только процессы текущего прогона ----------

    @Test
    void foreignProcessStaysAliveAfterTimeoutCancelAndQuickExitCleanups() throws Exception {
        Process foreign = new ProcessBuilder(ChildCommand.java(), "-cp",
                ChildCommand.args("sleep", "60000").get(1), "baton.proc.TestChild", "sleep", "60000")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            Thread.sleep(500);
            runner.run(req(Duration.ofSeconds(3), null, "spawn", "sleep"), null);
            runner.run(req(Duration.ofSeconds(30), null, "spawn", "exit"), null);
            runner.run(req(Duration.ofSeconds(30), null, "chain", "wait"), null);
            CancelToken cancel = new CancelToken();
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                cancel.cancel();
            });
            runner.run(req(Duration.ofSeconds(60), null, "spawn", "sleep"), cancel);
            assertTrue(foreign.isAlive(), "посторонний процесс не должен быть затронут очисткой");
        } finally {
            foreign.destroyForcibly();
            foreign.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test
    void onlyProcessesStartedDuringTheRunCanBeDescendantsOfAnExitedParent() {
        java.time.Instant launched = java.time.Instant.parse("2026-11-29T10:00:00Z");
        java.time.Instant exited = launched.plusSeconds(5);
        assertTrue(ProcessRunner.startedWithinRun(launched.plusSeconds(1), launched, exited));
        assertTrue(ProcessRunner.startedWithinRun(launched, launched, exited));
        assertFalse(ProcessRunner.startedWithinRun(launched.minusSeconds(1), launched, exited),
                "процесс, существовавший до запуска, — посторонний");
        assertFalse(ProcessRunner.startedWithinRun(exited.plusSeconds(1), launched, exited),
                "процесс, начатый после выхода родителя (повторное использование PID), — посторонний");
        assertFalse(ProcessRunner.startedWithinRun(null, launched, exited), "неизвестное время старта — не трогаем");
    }
    @Test
    void captureKeepsBothStreamsFromTheStartBeyondMemoryBufferWhileParsingBufferStaysBounded() throws Exception {
        OutputCapture capture = new OutputCapture(tmp.resolve("out.bin"), tmp.resolve("err.bin"));
        ProcessResult r = runner.run(req(Duration.ofSeconds(60), null, "flood", "600000", "3"), null, capture);
        assertEquals(3, r.exitCode());
        assertTrue(r.stdout().endsWith("[вывод усечён]"), "буфер разбора ограничен");
        String out = java.nio.file.Files.readString(capture.stdoutFile(), java.nio.charset.StandardCharsets.UTF_8);
        String err = java.nio.file.Files.readString(capture.stderrFile(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(out.startsWith("НАЧАЛО-STDOUT") && out.contains("КОНЕЦ-STDOUT") && out.length() > 600_000);
        assertTrue(err.startsWith("НАЧАЛО-STDERR") && err.contains("КОНЕЦ-STDERR") && err.length() > 600_000);
        assertEquals(null, capture.stdoutError());
        assertEquals(null, capture.stderrError());
    }

    @Test
    void captureWriteFailureIsRecordedAndDoesNotBreakTheRun() {
        OutputCapture capture = new OutputCapture(tmp.resolve("нет-папки").resolve("out.bin"), tmp.resolve("err.bin"));
        ProcessResult r = runner.run(req(Duration.ofSeconds(30), null, "exit", "0"), null, capture);
        assertEquals(Outcome.EXITED, r.outcome());
        assertTrue(r.stdout().contains("выход"), "обычный захват работает");
        assertTrue(capture.stdoutError() != null && capture.stdoutError().contains("не открыт"));
        assertEquals(null, capture.stderrError());
    }
}
