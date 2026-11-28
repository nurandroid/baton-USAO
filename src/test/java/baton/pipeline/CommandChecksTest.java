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

    @TempDir
    Path tmp;

    Path proto;
    Path tempBase;
    CommandChecks checks;
    final List<String> journaled = new java.util.ArrayList<>();
    CheckJournal journal = (d, cycle, r) -> journaled.add(cycle + ":" + r.name() + ":" + r.status());

    @BeforeEach
    void setUp() throws IOException {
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
}
