package baton.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import baton.pipeline.Integrations.AgentOutcome;
import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.Defect;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.Status;
import baton.pipeline.Integrations.Verdict;
import baton.proc.CancelToken;
import baton.proc.ChildCommand;
import baton.proc.ProcessRunner;
import baton.tree.TreeSnapshot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Конвейер с реальными командами, копией, SHA-256 и доказательствами на диске; агенты — имитации. */
class RealPipelineTest {

    /** Вне @TempDir: Windows может ещё держать папку после остановки процессов, удаление — с повторами. */
    Path tmp;

    @org.junit.jupiter.api.AfterEach
    void deleteTmp() {
        baton.proc.TestFiles.deleteWithRetry(tmp);
    }

    Path spec;
    Path lock;
    Path tempBase;
    List<CheckCommand> commands;
    boolean writeReadme;
    boolean journalFailure;
    baton.agent.HostEnvironment.Locator useHostEnvironment;
    boolean executorWritesPythonExe;
    final CancelToken cancelToken = new CancelToken();
    java.util.function.Consumer<Integrations.CheckResult> journalAfter = r -> { };
    boolean uncheckedJournalError;
    java.util.function.Predicate<Integrations.CheckResult> journalFailsOn = r -> false;
    ProcessRunner runner = new ProcessRunner();
    String readmeText = "Запуск: java App";
    Runnable duringReview = () -> { };
    final List<List<Defect>> fixes = new ArrayList<>();
    ByteArrayOutputStream outBuffer;

    @BeforeEach
    void setUp() throws IOException {
        tmp = Files.createTempDirectory("baton-test-");
        spec = tmp.resolve("task.md");
        Files.writeString(spec, "ТЗ: утилита");
        lock = tmp.resolve("baton.lock");
        tempBase = Files.createDirectories(tmp.resolve("tmpbase"));
        commands = List.of(command("ok", "exit", "0"));
        writeReadme = true;
    }

    static CheckCommand command(String id, String... mode) {
        return new CheckCommand(id, ChildCommand.java(), ChildCommand.args(mode), Duration.ofSeconds(30));
    }

    String out() {
        return outBuffer.toString(StandardCharsets.UTF_8);
    }

    int run(Path proto) {
        outBuffer = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBuffer, true, StandardCharsets.UTF_8);
        DiskEvidenceStore store = new DiskEvidenceStore(Clock.systemUTC());
        Integrations in = new Integrations(
                s -> new Plan("План: сделать утилиту", false, commands),
                useHostEnvironment == null ? noEnvironment()
                        : new baton.agent.HostEnvironment(runner, cancelToken, tempBase, useHostEnvironment),
                new Integrations.Executor() {
                    @Override
                    public AgentOutcome implement(Path dir, String s, Plan p) throws IOException {
                        Files.createDirectories(dir.resolve("src"));
                        Files.writeString(dir.resolve("src/App.java"), "class App {}");
                        if (executorWritesPythonExe) {
                            Files.copy(Path.of(ChildCommand.java()), dir.resolve("python.exe"));
                        }
                        if (writeReadme) {
                            Files.writeString(dir.resolve("README.md"), readmeText);
                        }
                        return AgentOutcome.done();
                    }

                    @Override
                    public AgentOutcome fix(Path dir, List<Defect> defects) throws IOException {
                        fixes.add(defects);
                        Files.writeString(dir.resolve("ok.flag"), "исправлено");
                        return AgentOutcome.done();
                    }
                },
                new CommandChecks(runner, tempBase, cancelToken, (d, c, r) -> {
                    if (journalFailure || journalFailsOn.test(r)) {
                        if (uncheckedJournalError) {
                            throw new java.io.UncheckedIOException(new IOException("журнал недоступен"));
                        }
                        throw new IOException("журнал недоступен");
                    }
                    store.append(d, c, r);
                    journalAfter.accept(r);
                }),
                dir -> {
                    duringReview.run();
                    return new Review(Verdict.APPROVED, "Принять", List.of());
                },
                new TreeFingerprint(),
                store);
        return BatonCli.run(new String[] {spec.toString(), proto.toString()},
                Sim.answer("да\n"), out, in, lock, cancelToken);
    }

    @Test
    void successLeavesReadableEvidenceAndReleasesLock() throws Exception {
        Path proto = tmp.resolve("proto");
        assertEquals(0, run(proto), out());
        assertTrue(out().contains("PASS"));
        assertFalse(Files.exists(lock));
        Path evidence = onlyRunFolder(tmp.resolve("proto.baton"));
        for (String f : List.of("plan.txt", "checks.txt", "fingerprint.txt", "review.txt", "report.txt")) {
            assertTrue(Files.size(evidence.resolve(f)) > 0, f);
        }
        assertEquals(TreeSnapshot.of(proto).fingerprint(),
                Files.readString(evidence.resolve("fingerprint.txt")).strip());
        assertTrue(Files.readString(evidence.resolve("checks.txt")).contains("код выхода: 0"));
    }

    @Test
    void nonZeroCodeLeadsToFixThenPass() throws Exception {
        commands = List.of(command("flag", "require", "ok.flag"));
        Path proto = tmp.resolve("proto");
        assertEquals(0, run(proto), out());
        assertEquals(1, fixes.size());
        assertTrue(fixes.get(0).get(0).description().contains("flag"));
        assertTrue(Files.exists(proto.resolve("ok.flag")));
    }

    @Test
    void missingCommandStopsWithoutFixAndKeepsPartialWorkAndPreviousAttempt() throws Exception {
        commands = List.of(new CheckCommand("gone", "нет-такой-программы-xyz", List.of(), Duration.ofSeconds(5)));
        Path first = tmp.resolve("first");
        assertEquals(1, run(first), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе CHECKS"));
        assertEquals(0, fixes.size());
        assertTrue(Files.exists(first.resolve("src/App.java")), "частичный результат сохранён");
        Path stopped = onlyRunFolder(tmp.resolve("first.baton"));
        assertTrue(Files.readString(stopped.resolve("report.txt")).contains("CHECKS"));
        assertFalse(Files.exists(lock));

        commands = List.of(command("ok", "exit", "0"));
        assertEquals(0, run(tmp.resolve("second")), out());
        assertTrue(Files.exists(stopped.resolve("report.txt")), "прежняя попытка не затронута");
    }

    @Test
    void originalChangedDuringReviewStopsBeforePass() throws Exception {
        Path proto = tmp.resolve("proto");
        duringReview = () -> {
            try {
                Files.writeString(proto.resolve("src/App.java"), "class Hacked {}");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        };
        assertEquals(1, run(proto), out());
        assertTrue(out().contains("изменился"));
        assertFalse(out().contains("PASS\n"));
        assertFalse(Files.exists(lock));
    }

    @Test
    void exitCodeSevenThenFixShowsBothResultsInEvidence() throws Exception {
        commands = List.of(command("flag", "require", "ok.flag", "7"));
        Path proto = tmp.resolve("proto");
        assertEquals(0, run(proto), out());
        String checks = Files.readString(onlyRunFolder(tmp.resolve("proto.baton")).resolve("checks.txt"));
        assertTrue(checks.contains("Цикл 1") && checks.contains("код выхода: 7"), checks);
        assertTrue(checks.contains("Цикл 2") && checks.contains("код выхода: 0"), checks);
    }

    @Test
    void headingOnlyReadmeExcludesPass() throws Exception {
        readmeText = "# Прототип\n";
        assertEquals(1, run(tmp.resolve("proto")), out());
        assertTrue(out().contains("RUN_INSTRUCTIONS"));
    }

    @Test
    void missingRunInstructionsExcludePass() throws Exception {
        writeReadme = false;
        assertEquals(1, run(tmp.resolve("proto")), out());
        assertTrue(out().contains("RUN_INSTRUCTIONS"));
    }

    @Test
    void checksNeverTouchOriginalEvenWhenBuildCreatesFiles() throws Exception {
        commands = List.of(command("build", "touch", "build.out"));
        Path proto = tmp.resolve("proto");
        assertEquals(0, run(proto), out());
        assertFalse(Files.exists(proto.resolve("build.out")));
    }

    // ---------- журнал проверок: запись после каждой команды ----------

    @Test
    void allNonBlankPlanIdentifiersAreRunAndJournaled() throws Exception {
        commands = List.of(command("unit tests", "exit", "0"), command("компиляция", "exit", "0"),
                command("invalid|name", "exit", "0"));
        assertEquals(0, run(tmp.resolve("proto")), out());
        String checks = Files.readString(onlyRunFolder(tmp.resolve("proto.baton")).resolve("checks.txt"));
        assertTrue(checks.contains("== unit tests — PASSED") && checks.contains("== компиляция — PASSED")
                && checks.contains("== invalid|name — PASSED"), checks);
    }

    @Test
    void secondCommandJournalFailureStopsButFirstCommandOutputIsAlreadyOnDisk() throws Exception {
        commands = List.of(command("first", "exit", "0"), command("second", "exit", "0"));
        journalFailsOn = r -> r.name().equals("second");
        Path proto = tmp.resolve("proto");

        assertEquals(1, run(proto), out());

        assertTrue(out().contains("ОСТАНОВКА на этапе CHECKS"), out());
        assertFalse(out().contains("PASS\n"));
        Path folder = onlyRunFolder(tmp.resolve("proto.baton"));
        String checks = Files.readString(folder.resolve("checks.txt"));
        assertTrue(checks.contains("Цикл 1") && checks.contains("first") && checks.contains("выход"), checks);
        assertFalse(Files.exists(lock));
    }

    @Test
    void journalWriteFailureIsTechnicalStopWithoutPass() throws Exception {
        journalFailure = true;
        assertEquals(1, run(tmp.resolve("proto")), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе CHECKS"), out());
        assertTrue(out().contains("журнал недоступен"), out());
        assertFalse(out().contains("PASS\n"));
    }

    @Test
    void journalHasEachCycleHeaderOnceAndKeepsPreviousCycles() throws Exception {
        commands = List.of(command("flag", "require", "ok.flag", "7"), command("second", "exit", "0"));
        Path proto = tmp.resolve("proto");
        // цикл 1: код 7 -> исправление; цикл 2 пройдёт, затем ревью принимает
        assertEquals(0, run(proto), out());
        String checks = Files.readString(onlyRunFolder(tmp.resolve("proto.baton")).resolve("checks.txt"));
        assertEquals(1, checks.split("# Цикл 1", -1).length - 1, checks);
        assertEquals(1, checks.split("# Цикл 2", -1).length - 1, checks);
        assertTrue(checks.contains("код выхода: 7") && checks.contains("код выхода: 0"));
    }


    // ---------- замок при сбое журнала, полнота журнала, кириллические идентификаторы ----------

    static CheckCommand shortCommand(String id, int seconds, String... mode) {
        return new CheckCommand(id, ChildCommand.java(), ChildCommand.args(mode), Duration.ofSeconds(seconds));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "result, false", "result, true", "skipped, false", "skipped, true", "both, false", "both, true"})
    void unconfirmedStopWithBrokenJournalStillKeepsLockAndReportsItsPath(String point, boolean unchecked)
            throws Exception {
        runner = new ProcessRunner(handles -> { }, Duration.ofMillis(500));
        uncheckedJournalError = unchecked;
        journalFailsOn = r -> point.equals("both")
                || (point.equals("result") && r.status() == Status.UNCONFIRMED)
                || (point.equals("skipped") && r.status() == Status.SKIPPED);
        commands = List.of(shortCommand("hang", 1, "sleep", "60000"), command("next", "exit", "0"));
        try {
            assertEquals(1, run(tmp.resolve("proto")), out());
            assertTrue(Files.exists(lock), "замок остаётся");
            assertTrue(out().contains("Замок оставлен: " + lock), out());
            assertTrue(out().contains("ОСТАНОВКА на этапе CHECKS"), out());
            assertTrue(out().contains("не подтверждено"), "причина остановки названа: " + out());
            assertFalse(out().contains("PASS\n"));
        } finally {
            killJavaChildren();
        }
    }

    static void killJavaChildren() {
        ProcessHandle.current().children()
                .filter(h -> h.info().command().map(c -> c.contains("java")).orElse(false))
                .forEach(h -> {
                    h.descendants().forEach(ProcessHandle::destroyForcibly);
                    h.destroyForcibly();
                    try {
                        h.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                        // ждём освобождения рабочей папки
                    }
                });
    }

    @Test
    void checksJournalReplacedByForeignTextExcludesPass() throws Exception {
        duringReview = () -> rewriteChecksJournal(text -> "посторонний непустой текст\n");
        assertEquals(1, run(tmp.resolve("proto")), out());
        assertTrue(out().contains("CHECK_RESULTS"), out());
        assertFalse(out().contains("PASS\n"));
    }

    @Test
    void checksJournalLosingOneRecordExcludesPass() throws Exception {
        commands = List.of(command("one", "exit", "0"), command("two", "exit", "0"));
        duringReview = () -> rewriteChecksJournal(text -> text.substring(0, text.lastIndexOf("== two")));
        assertEquals(1, run(tmp.resolve("proto")), out());
        assertTrue(out().contains("CHECK_RESULTS"), out());
        assertFalse(out().contains("PASS\n"));
    }

    private void rewriteChecksJournal(java.util.function.UnaryOperator<String> change) {
        try (Stream<Path> runs = Files.list(tmp.resolve("proto.baton"))) {
            Path journal = runs.findFirst().orElseThrow().resolve("checks.txt");
            Files.writeString(journal, change.apply(Files.readString(journal)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void cyrillicCommandIdIsRunAndJournaled() throws Exception {
        commands = List.of(command("компиляция", "exit", "0"));
        assertEquals(0, run(tmp.resolve("proto")), out());
        String checks = Files.readString(onlyRunFolder(tmp.resolve("proto.baton")).resolve("checks.txt"));
        assertTrue(checks.contains("== компиляция — PASSED") && checks.contains("выход"), checks);
    }
    private static Integrations.Environment noEnvironment() {
        return p -> List.of();
    }

    private static Path onlyRunFolder(Path base) throws IOException {
        try (Stream<Path> s = Files.list(base)) {
            List<Path> all = s.toList();
            assertEquals(1, all.size());
            return all.get(0);
        }
    }

    // ---------- отмена после записи результата первой команды ----------

    @Test
    void cancelAfterFirstCommandResultStopsRunWithoutSecondCommandOrPass() throws Exception {
        commands = List.of(command("first", "exit", "0"), command("second", "touch", "second-ran.txt"));
        journalAfter = r -> cancelToken.cancel();
        Path proto = tmp.resolve("proto");
        assertEquals(1, run(proto), out());
        assertTrue(out().contains("отмена"), out());
        assertFalse(out().contains("PASS\n"));
        String checks = Files.readString(onlyRunFolder(tmp.resolve("proto.baton")).resolve("checks.txt"));
        assertTrue(checks.contains("== first — PASSED") && !checks.contains("== second"), checks);
        assertFalse(Files.exists(lock), "остановка подтверждена — замок снят");
    }

    // ---------- подмена проверенного Python файлом из прототипа ----------

    @Test
    void prototypeCannotReplaceVerifiedHostPythonWithItsOwnPythonExe() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path hostDir = Files.createDirectories(tmp.resolve("host-python"));
        Path hostMarker = tmp.resolve("host-python-ran.txt");
        Path host = hostDir.resolve("python.cmd");
        Files.writeString(host, "@echo off\r\nif \"%~1\"==\"--version\" (\r\n  echo Python 3.12.1\r\n  exit /b 0\r\n)\r\n"
                + "echo ran> \"" + hostMarker + "\"\r\nexit /b 0\r\n");
        useHostEnvironment = exe -> List.of(host);
        executorWritesPythonExe = true;
        commands = List.of(new CheckCommand("tests", "python.exe", List.of("-m", "pytest"),
                java.time.Duration.ofSeconds(30)));
        Path proto = tmp.resolve("proto");

        assertEquals(0, run(proto), out());

        assertTrue(Files.exists(proto.resolve("python.exe")), "исполнитель создал свой python.exe");
        assertTrue(Files.exists(hostMarker), "выполнен подтверждённый Python хоста");
        assertTrue(out().contains(host.toAbsolutePath().toString()), "путь показан в плане: " + out());
        String checks = Files.readString(onlyRunFolder(tmp.resolve("proto.baton")).resolve("checks.txt"));
        assertTrue(checks.contains("команда: " + host.toAbsolutePath()), "в журнале фактически выполненная команда");
        assertFalse(checks.contains("команда: python.exe"), checks);
    }

    // ---------- отсутствующий mvnw.cmd и одноимённая команда в PATH ----------

    @Test
    void missingWrapperStopsAtChecksByNameAndPathCommandIsNotRun() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path shadowDir = Files.createDirectories(tmp.resolve("shadow-path"));
        Path marker = tmp.resolve("path-mvnw-ran.txt");
        Files.writeString(shadowDir.resolve("mvnw.cmd"), "@echo off\r\necho ran> \"" + marker + "\"\r\nexit /b 0\r\n");
        runner = new ProcessRunner(baton.proc.TreeKiller.platform(), java.time.Duration.ofSeconds(10),
                java.util.Map.of("PATH", shadowDir + java.io.File.pathSeparator + System.getenv("PATH")));
        commands = List.of(new CheckCommand("build", "mvnw.cmd", List.of("verify"), java.time.Duration.ofSeconds(30)));

        assertEquals(1, run(tmp.resolve("proto")), out());

        assertTrue(out().contains("ОСТАНОВКА на этапе CHECKS"), out());
        assertTrue(out().contains("mvnw.cmd") && out().contains("не найден"), out());
        assertFalse(Files.exists(marker), "команда из PATH не запускалась");
        assertEquals(0, fixes.size(), "техническая остановка без исправления");
    }
}
