package baton;

import baton.agent.ClaudeExecutor;
import baton.agent.CliConfig;
import baton.agent.CliPreflight;
import baton.agent.CodexRoles;
import baton.agent.HostEnvironment;
import baton.pipeline.BatonCli;
import baton.pipeline.CommandChecks;
import baton.pipeline.ConsoleCopy;
import baton.pipeline.DiskEvidenceStore;
import baton.pipeline.Integrations;
import baton.pipeline.TreeFingerprint;
import baton.proc.CallLog;
import baton.proc.CancelToken;
import baton.proc.ProcessRunner;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

public final class Main {

    /** Сколько ждать штатной остановки текущего вызова после Ctrl+C. */
    private static final long CANCEL_WAIT_MS = 120_000;

    private Main() {
    }

    /** Ctrl+C перехвачен: JVM уже завершается, хук ждёт этот поток. */
    private static final java.util.concurrent.atomic.AtomicBoolean SHUTTING_DOWN =
            new java.util.concurrent.atomic.AtomicBoolean();

    public static void main(String[] args) {
        int code = run(args, System.out);
        if (shouldExit(code, SHUTTING_DOWN.get())) {
            System.exit(code);
        }
    }

    /**
     * После Ctrl+C JVM уже в завершении: вызов {@code System.exit} из основного потока заблокировался бы навсегда,
     * а хук отмены ждал бы его до таймаута. Поэтому поток просто возвращается из main.
     */
    static boolean shouldExit(int code, boolean jvmShuttingDown) {
        return code != 0 && !jvmShuttingDown;
    }

    /** Если папка доказательств не создавалась (ранняя остановка), создаётся ради console.txt. */
    private static void finishConsoleCopy(String[] args, ConsoleCopy copy, DiskEvidenceStore evidence) {
        try {
            if (args.length == 2 && !copy.attached()) {
                evidence.runFolder(Path.of(args[1]));
            }
        } catch (Exception e) {
            // копия консоли — только удобство: остановка и её причина уже показаны
        }
    }

    static int run(String[] args, PrintStream out) {
        return run(args, out, BatonCli.defaultLockFile(), System.getenv());
    }

    static int run(String[] args, PrintStream consoleOut, Path lockFile, Map<String, String> env) {
        if (args.length == 0) {
            consoleOut.println("БАТОН");
            return 0;
        }
        // Вывод дублируется в console.txt (UTF-8) папки доказательств, независимо от кодовой страницы консоли.
        ConsoleCopy copy = new ConsoleCopy(consoleOut, consoleOut.charset());
        PrintStream out = new PrintStream(copy, true, java.nio.charset.StandardCharsets.UTF_8);
        CancelToken cancel = new CancelToken();
        CliConfig config = CliConfig.fromEnvironment(env);
        ProcessRunner runner = new ProcessRunner();
        Path tempBase = Path.of(System.getProperty("java.io.tmpdir"));
        CallLog callLog = new CallLog(tempBase);
        DiskEvidenceStore evidence = new DiskEvidenceStore(Clock.systemUTC(), callLog);
        evidence.onRunFolder(folder -> copy.attach(folder.resolve("console.txt")));
        CodexRoles codex = new CodexRoles(config, runner, cancel, callLog);
        Integrations wired = new Integrations(
                codex.architect(),
                new HostEnvironment(runner, cancel, tempBase),
                new ClaudeExecutor(config, runner, cancel, callLog),
                new CommandChecks(runner, tempBase, cancel, evidence),
                codex.reviewer(),
                new TreeFingerprint(),
                evidence,
                new CliPreflight(config, runner, cancel, env, callLog));

        // Ctrl+C: прекратить переходы и дождаться подтверждённой остановки дерева текущего вызова.
        Thread worker = Thread.currentThread();
        Thread hook = new Thread(() -> {
            SHUTTING_DOWN.set(true);
            cancel.cancel();
            try {
                worker.join(CANCEL_WAIT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "baton-cancel");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            return BatonCli.run(args, System.in, out, wired, lockFile, cancel);
        } finally {
            finishConsoleCopy(args, copy, evidence);
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // JVM уже завершается по Ctrl+C: хук дожидается этого потока
            }
        }
    }
}
