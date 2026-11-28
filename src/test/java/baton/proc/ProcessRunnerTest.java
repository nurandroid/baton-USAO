package baton.proc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import baton.proc.ProcessResult.Outcome;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcessRunnerTest {

    @TempDir
    Path tmp;

    final ProcessRunner runner = new ProcessRunner();

    ProcessRequest req(Duration timeout, String stdin, String... mode) {
        return new ProcessRequest(ChildCommand.java(), ChildCommand.args(mode), tmp, stdin, timeout);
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
        ProcessResult r = runner.run(req(Duration.ofSeconds(30), null, "spawn", "exit"), null);
        assertEquals(Outcome.EXITED, r.outcome());
        assertEquals(0, r.exitCode());
        assertTrue(r.terminationConfirmed(), r.toString());
        assertFalse(alive(grandchildPid(r)), "живой потомок после выхода родителя должен быть остановлен");
    }

    @Test
    void unconfirmedTerminationIsReportedWithSurvivors() {
        ProcessRunner lazy = new ProcessRunner(handles -> { }, Duration.ofMillis(600));
        ProcessResult r = lazy.run(req(Duration.ofSeconds(1), null, "sleep", "60000"), null);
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
        ProcessResult r = broken.run(req(Duration.ofSeconds(1), null, "sleep", "60000"), null);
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
}
