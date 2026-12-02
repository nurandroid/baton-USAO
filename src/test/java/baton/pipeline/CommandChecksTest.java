package baton.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.CheckResult;
import baton.pipeline.Integrations.Status;
import baton.proc.CancelToken;
import baton.proc.ChildCommand;
import baton.proc.ProcessRunner;
import baton.tree.TreeException;
import baton.tree.TreeSnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommandChecksTest {

    /** Вне @TempDir: Windows может ещё держать папку после остановки процессов, удаление — с повторами. */
    Path tmp;

    @org.junit.jupiter.api.AfterEach
    void deleteTmp() {
        baton.proc.TestFiles.deleteWithRetry(tmp);
    }

    Path proto;
    Path tempBase;
    CommandChecks checks;
    final List<String> journaled = new java.util.ArrayList<>();
    CheckJournal journal = (d, cycle, r) -> journaled.add(cycle + ":" + r.name() + ":" + r.status());

    @BeforeEach
    void setUp() throws IOException {
        tmp = Files.createTempDirectory("baton-test-");
        proto = Files.createDirectories(tmp.resolve("proto"));
        Files.createDirectories(proto.resolve("src"));
        Files.writeString(proto.resolve("src/A.java"), "class A {}");
        Files.writeString(proto.resolve("README.md"), "запуск");
        Files.createDirectories(proto.resolve("empty"));
        tempBase = Files.createDirectories(tmp.resolve("tmpbase"));
        checks = new CommandChecks(new ProcessRunner(), tempBase, new CancelToken(), journal);
    }

    static CheckCommand cmd(String id, int timeoutSeconds, String... mode) {
        return new CheckCommand(id, ChildCommand.java(), ChildCommand.args(mode), Duration.ofSeconds(timeoutSeconds));
    }

    static CheckCommand cmd(String id, String... mode) {
        return cmd(id, 30, mode);
    }

    static CheckResult byId(List<CheckResult> results, String id) {
        return results.stream().filter(r -> r.name().equals(id)).findFirst().orElseThrow();
    }

    long tempEntries() throws IOException {
        try (Stream<Path> s = Files.list(tempBase)) {
            return s.count();
        }
    }

    @Test
    void zeroIsSuccessAndNonZeroIsDefectWithoutSkippingTheRest() throws Exception {
        List<CheckResult> r = checks.run(proto, List.of(cmd("bad", "exit", "3"), cmd("ok", "exit", "0")));
        assertEquals(Status.FAILED, byId(r, "bad").status());
        assertEquals(3, byId(r, "bad").exitCode());
        assertTrue(byId(r, "bad").details().contains("код 3"));
        assertEquals(Status.PASSED, byId(r, "ok").status());
        assertEquals(0, byId(r, "ok").exitCode());
        assertTrue(byId(r, "ok").command().contains("TestChild"));
        assertTrue(byId(r, "bad").stdout().contains("выход"));
    }

    @Test
    void missingExecutableIsTechnicalErrorAndRestIsSkipped() throws Exception {
        List<CheckResult> r = checks.run(proto, List.of(
                new CheckCommand("gone", "нет-такой-программы-xyz", List.of(), Duration.ofSeconds(5)),
                cmd("next", "exit", "0")));
        assertEquals(Status.ERROR, byId(r, "gone").status());
        assertEquals(Status.SKIPPED, byId(r, "next").status());
    }

    @Test
    void timeoutIsTechnicalErrorAndRestIsSkipped() throws Exception {
        List<CheckResult> r = checks.run(proto, List.of(cmd("slow", 2, "sleep", "60000"), cmd("next", "exit", "0")));
        assertEquals(Status.ERROR, byId(r, "slow").status());
        assertTrue(byId(r, "slow").details().contains("таймаут"));
        assertEquals(Status.SKIPPED, byId(r, "next").status());
    }

    @Test
    void commandsOfOneCycleShareCopyAndNextCycleGetsFreshOne() throws Exception {
        List<CheckResult> first = checks.run(proto, List.of(cmd("make", "touch", "marker.txt"),
                cmd("look", "see", "marker.txt")));
        assertTrue(byId(first, "look").stdout().contains("есть"), byId(first, "look").stdout());
        assertFalse(Files.exists(proto.resolve("marker.txt")), "оригинал не затронут");

        List<CheckResult> second = checks.run(proto, List.of(cmd("look", "see", "marker.txt")));
        assertTrue(byId(second, "look").stdout().contains("нет"), byId(second, "look").stdout());
        assertEquals(0, tempEntries(), "временные копии удалены");
    }

    @Test
    void newBuildFilesAreAllowed() throws Exception {
        List<CheckResult> r = checks.run(proto, List.of(cmd("build", "touch", "build.out")));
        assertEquals(Status.PASSED, byId(r, "build").status());
    }

    @Test
    void deletedSourceFileIsDetectedAfterCommand() throws Exception {
        List<CheckResult> r = checks.run(proto, List.of(cmd("evil", "delete", "src/A.java"), cmd("next", "exit", "0")));
        assertEquals(Status.ERROR, byId(r, "evil").status());
        assertTrue(byId(r, "evil").details().contains("src/A.java"), byId(r, "evil").details());
        assertEquals(Status.SKIPPED, byId(r, "next").status());
        assertTrue(Files.exists(proto.resolve("src/A.java")), "оригинал сохранён");
    }

    @Test
    void deletedSourceEmptyDirectoryIsDetectedAfterCommand() throws Exception {
        List<CheckResult> r = checks.run(proto, List.of(cmd("evil", "delete", "empty")));
        assertEquals(Status.ERROR, byId(r, "evil").status());
        assertTrue(byId(r, "evil").details().contains("empty"));
    }

    @Test
    void junctionInOriginalIsRejectedWithPath() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path target = Files.createDirectories(tmp.resolve("target-dir"));
        Path junction = proto.resolve("junc");
        Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), target.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assumeTrue(p.waitFor() == 0);
        try {
            TreeException e = assertThrows(TreeException.class, () -> checks.run(proto, List.of(cmd("ok", "exit", "0"))));
            assertTrue(e.getMessage().contains(junction.toString()));
            assertEquals(0, tempEntries());
        } finally {
            Files.delete(junction);
        }
    }

    @Test
    void unconfirmedTerminationIsReportedAndCopyIsKept() throws Exception {
        CommandChecks lazy = new CommandChecks(new ProcessRunner(handles -> { }, Duration.ofMillis(500)),
                tempBase, new CancelToken(), journal);
        List<CheckResult> r = lazy.run(proto, List.of(cmd("hang", 1, "sleep", "60000"), cmd("next", "exit", "0")));
        try {
            assertEquals(Status.UNCONFIRMED, byId(r, "hang").status());
            assertEquals(Status.SKIPPED, byId(r, "next").status());
            assertEquals(1, tempEntries(), "копия оставлена: процессы могут её удерживать");
        } finally {
            ProcessHandle.current().children().filter(h -> h.info().command().map(c -> c.contains("java")).orElse(false))
                    .forEach(h -> {
                        h.descendants().forEach(ProcessHandle::destroyForcibly);
                        h.destroyForcibly();
                        try {
                            h.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (Exception ignored) {
                            // ждём освобождения папки
                        }
                    });
        }
    }

    @Test
    void realFingerprintOfOriginalIsStableAcrossChecks() throws Exception {
        String before = TreeSnapshot.of(proto).fingerprint();
        checks.run(proto, List.of(cmd("ok", "exit", "0"), cmd("make", "touch", "x.txt")));
        assertEquals(before, TreeSnapshot.of(proto).fingerprint());
    }

    // ---------- журнал: запись сразу после каждой команды ----------

    @Test
    void resultIsJournaledBeforeNextCommandStarts() throws Exception {
        Path marker = tmp.resolve("journal.mark");
        CheckJournal markerJournal = (d, cycle, r) -> {
            if (r.name().equals("first")) {
                Files.writeString(marker, r.stdout());
            }
        };
        CommandChecks c = new CommandChecks(new ProcessRunner(), tempBase, new CancelToken(), markerJournal);
        List<CheckResult> r = c.run(proto, List.of(cmd("first", "exit", "0"),
                cmd("second", "require", marker.toString(), "3")));
        assertEquals(Status.PASSED, byId(r, "second").status(), "к старту второй команды запись первой уже на диске");
        assertTrue(Files.readString(marker).contains("выход"));
    }

    @Test
    void journalFailureAbortsRunBeforeNextCommand() throws Exception {
        Path ran = tmp.resolve("second-ran.txt");
        CommandChecks c = new CommandChecks(new ProcessRunner(), tempBase, new CancelToken(), (d, cycle, r) -> {
            throw new IOException("диск полон");
        });
        IOException e = assertThrows(IOException.class, () -> c.run(proto, List.of(cmd("first", "exit", "0"),
                cmd("second", "touch", ran.toString()))));
        assertTrue(e.getMessage().contains("диск полон"));
        assertFalse(Files.exists(ran), "вторая команда не должна запускаться");
        assertEquals(0, tempEntries(), "временная копия удалена");
    }

    @Test
    void everyNonBlankPlanIdentifierIsRunAndJournaled() throws Exception {
        List<CheckResult> r = checks.run(proto, List.of(cmd("unit tests", "exit", "0"),
                cmd("компиляция", "exit", "0"), cmd("invalid|name", "exit", "0")));
        assertEquals(3, r.size());
        assertTrue(r.stream().allMatch(x -> x.status() == Status.PASSED), r.toString());
        assertEquals(List.of("1:unit tests:PASSED", "1:компиляция:PASSED", "1:invalid|name:PASSED"), journaled);
    }

    @Test
    void cycleNumbersGrowAcrossRuns() throws Exception {
        checks.run(proto, List.of(cmd("a", "exit", "0")));
        checks.run(proto, List.of(cmd("a", "exit", "0")));
        assertEquals(List.of("1:a:PASSED", "2:a:PASSED"), journaled);
    }

    @Test
    void cyrillicCommandIdIsRunAndWrittenToJournal() throws Exception {
        List<CheckResult> r = checks.run(proto, List.of(cmd("компиляция", "exit", "0")));
        assertEquals(Status.PASSED, byId(r, "компиляция").status());
        assertEquals(List.of("1:компиляция:PASSED"), journaled);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "result, false", "result, true", "skipped, false", "skipped, true", "both, false", "both, true"})
    void brokenJournalCannotHideUnconfirmedTermination(String point, boolean unchecked) throws Exception {
        CheckJournal broken = (d, cycle, r) -> {
            boolean fails = point.equals("both")
                    || (point.equals("result") && r.status() == Status.UNCONFIRMED)
                    || (point.equals("skipped") && r.status() == Status.SKIPPED);
            if (fails) {
                if (unchecked) {
                    throw new java.io.UncheckedIOException(new IOException("диск полон"));
                }
                throw new IOException("диск полон");
            }
        };
        CommandChecks lazy = new CommandChecks(new ProcessRunner(handles -> { }, Duration.ofMillis(500)),
                tempBase, new CancelToken(), broken);
        try {
            List<CheckResult> r = lazy.run(proto, List.of(cmd("hang", 1, "sleep", "60000"),
                    cmd("next", "exit", "0")));
            assertEquals(Status.UNCONFIRMED, byId(r, "hang").status());
            assertEquals(Status.SKIPPED, byId(r, "next").status());
        } finally {
            RealPipelineTest.killJavaChildren();
        }
    }

    // ---------- отмена между командами ----------

    @Test
    void cancelAfterFirstResultWasJournaledPreventsSecondCommand() throws Exception {
        CancelToken token = new CancelToken();
        Path ran = tmp.resolve("second-ran.txt");
        CommandChecks c = new CommandChecks(new ProcessRunner(), tempBase, token, (d, cycle, r) -> {
            journaled.add(cycle + ":" + r.name() + ":" + r.status());
            token.cancel();
        });
        assertThrows(Integrations.Cancelled.class, () -> c.run(proto, List.of(cmd("first", "exit", "0"),
                cmd("second", "touch", ran.toString()))));
        assertEquals(List.of("1:first:PASSED"), journaled, "результат первой команды записан");
        assertFalse(Files.exists(ran), "вторая команда не запускалась");
        assertEquals(0, tempEntries(), "копия удалена");
    }

    // ---------- имя инструмента хоста не берётся из копии прототипа ----------

    @Test
    void bareHostToolNameIsNeverTakenFromPrototypeCopy() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path marker = tmp.resolve("shadow-ran.txt");
        Files.writeString(proto.resolve("shadowtool.cmd"), "@echo off\r\necho ran> \"" + marker + "\"\r\nexit /b 0\r\n");
        List<CheckResult> r = checks.run(proto, List.of(new CheckCommand("t", "shadowtool.cmd", List.of(),
                Duration.ofSeconds(30))));
        assertEquals(Status.ERROR, byId(r, "t").status(), "одноимённый файл копии не запускается");
        assertFalse(Files.exists(marker));
    }

    @Test
    void explicitProjectFilesAreStillRunFromPrototypeCopy() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path marker = tmp.resolve("mvnw-ran.txt");
        Files.writeString(proto.resolve("mvnw.cmd"), "@echo off\r\necho ran> \"" + marker + "\"\r\nexit /b 0\r\n");
        Files.createDirectories(proto.resolve("scripts"));
        Path marker2 = tmp.resolve("script-ran.txt");
        Files.writeString(proto.resolve("scripts").resolve("run.cmd"),
                "@echo off\r\necho ran> \"" + marker2 + "\"\r\nexit /b 0\r\n");
        List<CheckResult> r = checks.run(proto, List.of(
                new CheckCommand("a", "mvnw.cmd", List.of("verify"), Duration.ofSeconds(30)),
                new CheckCommand("b", "scripts\\run.cmd", List.of(), Duration.ofSeconds(30))));
        assertEquals(Status.PASSED, byId(r, "a").status(), r.toString());
        assertEquals(Status.PASSED, byId(r, "b").status(), r.toString());
        assertTrue(Files.exists(marker) && Files.exists(marker2));
    }

    // ---------- обязательный файл проекта отсутствует в копии ----------

    private ProcessRunner runnerWithShadowOnPath(Path shadowDir) {
        String path = shadowDir + java.io.File.pathSeparator + System.getenv("PATH");
        return new ProcessRunner(baton.proc.TreeKiller.platform(), Duration.ofSeconds(10), java.util.Map.of("PATH", path));
    }

    @Test
    void missingProjectFileInCopyStopsWithItsNameAndNeverRunsSameNamedCommandFromPath() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path shadowDir = Files.createDirectories(tmp.resolve("shadow-path"));
        Path marker = tmp.resolve("path-mvnw-ran.txt");
        Files.writeString(shadowDir.resolve("mvnw.cmd"), "@echo off\r\necho ran> \"" + marker + "\"\r\nexit /b 0\r\n");
        CommandChecks c = new CommandChecks(runnerWithShadowOnPath(shadowDir), tempBase, new CancelToken(), journal);

        List<CheckResult> r = c.run(proto, List.of(new CheckCommand("build", "mvnw.cmd", List.of("verify"),
                Duration.ofSeconds(30)), cmd("next", "exit", "0")));

        assertEquals(Status.ERROR, byId(r, "build").status());
        assertTrue(byId(r, "build").details().contains("mvnw.cmd"), byId(r, "build").details());
        assertTrue(byId(r, "build").details().contains("не найден"), byId(r, "build").details());
        assertEquals(Status.SKIPPED, byId(r, "next").status());
        assertFalse(Files.exists(marker), "одноимённая команда из PATH не запускалась");
    }

    @Test
    void missingRelativeProjectPathInCopyIsAlsoStoppedByName() throws Exception {
        List<CheckResult> r = checks.run(proto, List.of(new CheckCommand("script", "scripts\\run.cmd", List.of(),
                Duration.ofSeconds(30))));
        assertEquals(Status.ERROR, byId(r, "script").status());
        assertTrue(byId(r, "script").details().contains("scripts\\run.cmd"), byId(r, "script").details());
    }

    @Test
    void presentWrapperInCopyRunsEvenIfSameNamedCommandIsEarlierOnPath() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path shadowDir = Files.createDirectories(tmp.resolve("shadow-path"));
        Path pathMarker = tmp.resolve("path-mvnw-ran.txt");
        Path copyMarker = tmp.resolve("copy-mvnw-ran.txt");
        Files.writeString(shadowDir.resolve("mvnw.cmd"), "@echo off\r\necho ran> \"" + pathMarker + "\"\r\nexit /b 0\r\n");
        Files.writeString(proto.resolve("mvnw.cmd"), "@echo off\r\necho ran> \"" + copyMarker + "\"\r\nexit /b 0\r\n");
        CommandChecks c = new CommandChecks(runnerWithShadowOnPath(shadowDir), tempBase, new CancelToken(), journal);

        List<CheckResult> r = c.run(proto, List.of(new CheckCommand("build", "mvnw.cmd", List.of("verify"),
                Duration.ofSeconds(30))));

        assertEquals(Status.PASSED, byId(r, "build").status(), r.toString());
        assertTrue(Files.exists(copyMarker), "запущен wrapper из копии");
        assertFalse(Files.exists(pathMarker), "команда из PATH не запускалась");
    }

    // ---------- Ctrl+C: код выхода процесса после отмены не считается дефектом ----------

    @Test
    void nonZeroExitCausedByCancellationIsCancelNotDefect() throws Exception {
        CancelToken token = new CancelToken();
        ProcessRunner interrupted = new ProcessRunner() {
            @Override
            public baton.proc.ProcessResult run(baton.proc.ProcessRequest req, CancelToken cancel) {
                token.cancel(); // Ctrl+C дошёл и до самой команды: она завершилась с ненулевым кодом
                return new baton.proc.ProcessResult(baton.proc.ProcessResult.Outcome.EXITED, -1073741510,
                        "прервано", "", true, List.of(), "");
            }
        };
        CommandChecks c = new CommandChecks(interrupted, tempBase, token, journal);
        List<CheckResult> r = c.run(proto, List.of(cmd("build", "exit", "0"), cmd("next", "exit", "0")));
        assertEquals(Status.ERROR, byId(r, "build").status(), "не дефект: исправление не запускается");
        assertTrue(byId(r, "build").details().contains("отмена"), byId(r, "build").details());
        assertEquals(Status.SKIPPED, byId(r, "next").status());
    }

    @Test
    void buildOutputDirectoryLeftByExecutorIsNotCopiedAndDoesNotCountAsSourceDamage() throws Exception {
        Files.createDirectories(proto.resolve("target"));
        Files.writeString(proto.resolve("target/app.jar"), "старая сборка");
        List<CheckResult> r = checks.run(proto, List.of(cmd("stale", "see", "target/app.jar"),
                cmd("rebuild", "mkdirs-and-touch", "target/app.jar")));
        assertEquals(Status.PASSED, byId(r, "stale").status());
        assertTrue(byId(r, "stale").stdout().contains("нет"), "устаревшая сборка в копию не попала");
        assertEquals("старая сборка", Files.readString(proto.resolve("target/app.jar")), "оригинал не затронут");
    }

    @Test
    void absoluteLaunchablePathIsAcceptedEvenWhenItIsAnAppExecutionAliasNotARegularFile() throws Exception {
        assertTrue(CommandChecks.isLaunchableFile(Path.of(ChildCommand.java())));
        assertFalse(CommandChecks.isLaunchableFile(tmp.resolve("нет-такого.exe")));
        assertFalse(CommandChecks.isLaunchableFile(tmp), "каталог — не исполняемый файл");
    }

    @Test
    void absoluteMicrosoftStorePythonAliasIsLaunchableWhenPresent() throws Exception {
        String local = System.getenv("LOCALAPPDATA");
        Path alias = local == null ? null : Path.of(local, "Microsoft", "WindowsApps", "python.exe");
        org.junit.jupiter.api.Assumptions.assumeTrue(alias != null
                        && Files.exists(alias, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(alias),
                "ярлык Microsoft Store python.exe отсутствует на этой машине (нужен %LOCALAPPDATA%\\Microsoft\\"
                        + "WindowsApps\\python.exe, не обычный файл); проверка пропущена");
        assertTrue(CommandChecks.isLaunchableFile(alias), "ярлык приложения Windows запускается");
        boolean worked;
        try {
            Process probe = new ProcessBuilder(alias.toString(), "--version").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            worked = probe.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) && probe.exitValue() == 0;
            if (!worked) {
                probe.destroyForcibly();
            }
        } catch (java.io.IOException e) {
            worked = false; // Windows отказал в запуске ярлыка
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(worked,
                "ярлык Microsoft Store python.exe есть, но `python --version` по нему не работает (Python не "
                        + "установлен, ярлык-заглушка); проверка пропущена");
        List<CheckResult> r = checks.run(proto, List.of(new CheckCommand("py", alias.toString(),
                List.of("--version"), Duration.ofSeconds(30))));
        assertEquals(Status.PASSED, byId(r, "py").status(), byId(r, "py").details());
    }
}
