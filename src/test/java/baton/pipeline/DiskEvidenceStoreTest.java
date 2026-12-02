package baton.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import baton.pipeline.Integrations.Artifact;
import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.CheckResult;
import baton.pipeline.Integrations.Evidence;
import baton.pipeline.Integrations.Finding;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.Status;
import baton.pipeline.Integrations.StoppedEvidence;
import baton.pipeline.Integrations.Verdict;
import baton.tree.TreeSnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiskEvidenceStoreTest {

    @TempDir
    Path tmp;

    Path proto;
    final Clock fixed = Clock.fixed(Instant.parse("2026-11-28T10:00:00Z"), ZoneOffset.UTC);

    @BeforeEach
    void setUp() throws IOException {
        proto = Files.createDirectories(tmp.resolve("proto"));
        Files.writeString(proto.resolve("Main.java"), "class Main {}");
    }

    Evidence evidence() {
        Plan plan = new Plan("План работ", false,
                List.of(new CheckCommand("verify", "mvnw.cmd", List.of("verify"), Duration.ofMinutes(5))));
        CheckResult r = new CheckResult("verify", Status.PASSED, "код 0", "mvnw.cmd verify", 0, "BUILD OK", "");
        Review review = new Review(Verdict.APPROVED, "Принять", List.of(new Finding("мелочь", false)));
        return new Evidence(plan, "abc123", List.of(new Integrations.Cycle(1, List.of(r))), review,
                List.of("отчёт: всё хорошо"));
    }

    Path runFolderOf(DiskEvidenceStore store) throws IOException {
        return store.runFolder(proto);
    }

    @Test
    void successfulSaveWritesReadableEvidenceOutsidePrototype() throws Exception {
        Files.writeString(proto.resolve("README.md"), "Запуск: mvnw verify");
        String before = TreeSnapshot.of(proto).fingerprint();
        DiskEvidenceStore store = new DiskEvidenceStore(fixed);

        Set<Artifact> saved = store.save(proto, evidence());

        assertEquals(EnumSet.allOf(Artifact.class), saved);
        Path folder = runFolderOf(store);
        assertEquals(tmp.resolve("proto.baton"), folder.getParent());
        assertTrue(Files.readString(folder.resolve("plan.txt")).contains("План работ"));
        assertTrue(Files.readString(folder.resolve("plan.txt")).contains("mvnw.cmd verify"));
        String checks = Files.readString(folder.resolve("checks.txt"));
        assertTrue(checks.contains("BUILD OK") && checks.contains("код выхода: 0"));
        assertEquals("abc123", Files.readString(folder.resolve("fingerprint.txt")).strip());
        assertTrue(Files.readString(folder.resolve("review.txt")).contains("Принять"));
        assertTrue(Files.readString(folder.resolve("report.txt")).contains("всё хорошо"));
        assertEquals(before, TreeSnapshot.of(proto).fingerprint(), "прототип не изменён");
    }

    @Test
    void missingRunInstructionsAreNotConfirmed() throws Exception {
        Set<Artifact> saved = new DiskEvidenceStore(fixed).save(proto, evidence());
        assertFalse(saved.contains(Artifact.RUN_INSTRUCTIONS));
        assertTrue(saved.contains(Artifact.CHECK_RESULTS));
    }

    @Test
    void blankOrUnreadableInstructionsAreNotConfirmed() throws Exception {
        Files.writeString(proto.resolve("README.md"), "  \n\t");
        assertFalse(new DiskEvidenceStore(fixed).save(proto, evidence()).contains(Artifact.RUN_INSTRUCTIONS));

        Files.write(proto.resolve("README.md"), new byte[] {(byte) 0xC3, (byte) 0x28, (byte) 0xFF});
        assertFalse(new DiskEvidenceStore(fixed).save(proto, evidence()).contains(Artifact.RUN_INSTRUCTIONS));
    }

    @Test
    void headingOnlyInstructionsAreNotConfirmedButTextBesideHeadingIs() throws Exception {
        Files.writeString(proto.resolve("README.md"), "# Проект\n\n## Запуск\n");
        assertFalse(new DiskEvidenceStore(fixed).save(proto, evidence()).contains(Artifact.RUN_INSTRUCTIONS));

        Files.writeString(proto.resolve("README.md"), "# Проект\n\njava -jar app.jar\n");
        assertTrue(new DiskEvidenceStore(fixed).save(proto, evidence()).contains(Artifact.RUN_INSTRUCTIONS));
    }

    @Test
    void resultsOfAllCyclesAreWrittenInOrder() throws Exception {
        Files.writeString(proto.resolve("README.md"), "запуск");
        CheckResult seven = new CheckResult("verify", Status.FAILED, "код 7", "mvnw.cmd verify", 7, "red", "");
        CheckResult zero = new CheckResult("verify", Status.PASSED, "код 0", "mvnw.cmd verify", 0, "green", "");
        Evidence e = evidence();
        DiskEvidenceStore store = new DiskEvidenceStore(fixed);
        store.save(proto, new Evidence(e.plan(), "fp", List.of(new Integrations.Cycle(1, List.of(seven)),
                new Integrations.Cycle(2, List.of(zero))), e.review(), e.report()));
        String checks = Files.readString(runFolderOf(store).resolve("checks.txt"));
        assertTrue(checks.indexOf("Цикл 1") < checks.indexOf("код выхода: 7"));
        assertTrue(checks.indexOf("код выхода: 7") < checks.indexOf("Цикл 2"));
        assertTrue(checks.indexOf("Цикл 2") < checks.indexOf("код выхода: 0"));
        assertTrue(checks.contains("red") && checks.contains("green"));
    }

    @Test
    void runInstructionFileMayBeNamedRun() throws Exception {
        Files.writeString(proto.resolve("RUN.txt"), "java -jar app.jar");
        assertTrue(new DiskEvidenceStore(fixed).save(proto, evidence()).contains(Artifact.RUN_INSTRUCTIONS));
    }

    @Test
    void eachRunGetsOwnFolderAndPreviousAttemptIsKept() throws Exception {
        Files.writeString(proto.resolve("README.md"), "запуск");
        DiskEvidenceStore first = new DiskEvidenceStore(fixed);
        first.save(proto, evidence());
        DiskEvidenceStore second = new DiskEvidenceStore(fixed);
        second.save(proto, evidence());

        assertNotEquals(runFolderOf(first), runFolderOf(second));
        assertTrue(Files.exists(runFolderOf(first).resolve("report.txt")));
        try (Stream<Path> s = Files.list(tmp.resolve("proto.baton"))) {
            assertEquals(2, s.count());
        }
    }

    @Test
    void stoppedRunSavesWorkLogsAndReason() throws Exception {
        DiskEvidenceStore store = new DiskEvidenceStore(fixed);
        Evidence e = evidence();
        store.saveStopped(proto, new StoppedEvidence(e.plan(), "fp-1", e.cycles(), null,
                Stage.CHECKS, "таймаут проверки", List.of("план утверждён", "реализация выполнена")));
        Path folder = runFolderOf(store);
        String report = Files.readString(folder.resolve("report.txt"));
        assertTrue(report.contains("CHECKS") && report.contains("таймаут проверки")
                && report.contains("реализация выполнена"));
        assertTrue(Files.readString(folder.resolve("stopped.txt")).contains("таймаут проверки"));
        assertTrue(Files.readString(folder.resolve("checks.txt")).contains("BUILD OK"));
        assertFalse(Files.exists(folder.resolve("review.txt")));
    }

    @Test
    void journalAppendsRecordsAndLaterSaveDoesNotOverwriteOrDuplicateThem() throws Exception {
        Files.writeString(proto.resolve("README.md"), "запуск");
        DiskEvidenceStore store = new DiskEvidenceStore(fixed);
        CheckResult first = new CheckResult("a", Status.PASSED, "код 0", "tool a", 0, "ВЫВОД-А", "ошибка-А");
        CheckResult second = new CheckResult("b", Status.FAILED, "код 7", "tool b", 7, "ВЫВОД-Б", "");
        CheckResult third = new CheckResult("a", Status.PASSED, "код 0", "tool a", 0, "ВЫВОД-А2", "");
        store.append(proto, 1, first);
        String afterFirst = Files.readString(runFolderOf(store).resolve("checks.txt"));
        assertTrue(afterFirst.contains("ВЫВОД-А") && afterFirst.contains("ошибка-А"));
        store.append(proto, 1, second);
        store.append(proto, 2, third);

        Evidence e = evidence();
        store.save(proto, new Evidence(e.plan(), "fp", List.of(
                new Integrations.Cycle(1, List.of(first, second)), new Integrations.Cycle(2, List.of(third))),
                e.review(), e.report()));

        String checks = Files.readString(runFolderOf(store).resolve("checks.txt"));
        assertTrue(checks.startsWith(afterFirst), "прежние записи не перезаписаны");
        assertEquals(1, checks.split("# Цикл 1", -1).length - 1);
        assertEquals(1, checks.split("# Цикл 2", -1).length - 1);
        assertEquals(1, checks.split("ВЫВОД-А2", -1).length - 1);
        assertTrue(checks.indexOf("ВЫВОД-А") < checks.indexOf("ВЫВОД-Б")
                && checks.indexOf("ВЫВОД-Б") < checks.indexOf("# Цикл 2"));
    }

    @Test
    void stoppedSaveKeepsJournalOfInterruptedCycle() throws Exception {
        DiskEvidenceStore store = new DiskEvidenceStore(fixed);
        store.append(proto, 1, new CheckResult("a", Status.PASSED, "код 0", "tool a", 0, "ВЫВОД-А", ""));
        Evidence e = evidence();
        store.saveStopped(proto, new StoppedEvidence(e.plan(), null, List.of(), null, Stage.CHECKS,
                "сбой команды b", List.of("план утверждён")));
        String checks = Files.readString(runFolderOf(store).resolve("checks.txt"));
        assertTrue(checks.contains("ВЫВОД-А"));
        assertTrue(Files.readString(runFolderOf(store).resolve("report.txt")).contains("сбой команды b"));
    }

    @Test
    void incompleteOrForeignJournalIsNotConfirmedAsCheckResults() throws Exception {
        Files.writeString(proto.resolve("README.md"), "запуск");
        CheckResult a = new CheckResult("a", Status.PASSED, "код 0", "tool a", 0, "ВЫВОД-А", "");
        CheckResult b = new CheckResult("b", Status.PASSED, "код 0", "tool b", 0, "ВЫВОД-Б", "");
        Evidence e = evidence();
        Evidence full = new Evidence(e.plan(), "fp", List.of(new Integrations.Cycle(1, List.of(a, b))),
                e.review(), e.report());

        DiskEvidenceStore intact = new DiskEvidenceStore(fixed);
        intact.append(proto, 1, a);
        intact.append(proto, 1, b);
        assertTrue(intact.save(proto, full).contains(Artifact.CHECK_RESULTS));

        DiskEvidenceStore foreign = new DiskEvidenceStore(fixed);
        foreign.append(proto, 1, a);
        foreign.append(proto, 1, b);
        Files.writeString(runFolderOf(foreign).resolve("checks.txt"), "посторонний непустой текст\n");
        assertFalse(foreign.save(proto, full).contains(Artifact.CHECK_RESULTS));

        DiskEvidenceStore lost = new DiskEvidenceStore(fixed);
        lost.append(proto, 1, a);
        assertFalse(lost.save(proto, full).contains(Artifact.CHECK_RESULTS), "потеряна запись b");
    }

    @Test
    void cliOutputWriteFailureOfOneStreamReportsWhatIsAvailableAndKeepsReason() throws Exception {
        baton.proc.CallLog log = new baton.proc.CallLog(Files.createDirectories(tmp.resolve("spill")));
        DiskEvidenceStore store = new DiskEvidenceStore(fixed, log);
        baton.proc.CallLog.Call call = log.begin("PLAN", "архитектор");
        Files.writeString(call.capture().stdoutFile(), "полный stdout");
        Files.delete(call.capture().stderrFile()); // stderr сохранить не удастся
        call.fail("код выхода 3");
        List<String> lines = store.saveCliOutput(proto);
        String text = String.join("\n", lines);
        assertTrue(text.contains("код выхода 3"), text);
        assertTrue(text.contains("stdout: ") && text.contains(".stdout.txt"), text);
        assertTrue(text.contains("stderr: сохранить не удалось"), text);
        Path folder = store.runFolder(proto);
        assertEquals("полный stdout", Files.readString(folder.resolve("cli-01-PLAN-архитектор.stdout.txt")));
        assertFalse(Files.exists(folder.resolve("cli-01-PLAN-архитектор.stderr.txt")));
        assertTrue(Files.readString(folder.resolve("cli-failures.txt")).contains("код выхода 3"));
    }

    @Test
    void cliOutputOfSuccessfulCallsIsNotKeptAndTempFilesAreRemoved() throws Exception {
        Path spill = Files.createDirectories(tmp.resolve("spill2"));
        baton.proc.CallLog log = new baton.proc.CallLog(spill);
        DiskEvidenceStore store = new DiskEvidenceStore(fixed, log);
        baton.proc.CallLog.Call call = log.begin("CLI", "версия");
        Files.writeString(call.capture().stdoutFile(), "1.0");
        assertTrue(store.saveCliOutput(proto).isEmpty());
        try (Stream<Path> s = Files.list(spill)) {
            assertEquals(0, s.count(), "временные файлы удалены");
        }
        assertFalse(Files.exists(tmp.resolve("proto.baton")), "папка доказательств без сбоев не создаётся");
    }
}
