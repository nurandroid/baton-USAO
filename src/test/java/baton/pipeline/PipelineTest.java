package baton.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import baton.pipeline.Integrations.AgentOutcome;
import baton.pipeline.Integrations.Artifact;
import baton.pipeline.Integrations.CheckResult;
import baton.pipeline.Integrations.Finding;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.Source;
import baton.pipeline.Integrations.Status;
import baton.pipeline.Integrations.Verdict;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class PipelineTest {

    @TempDir
    Path tmp;

    Path spec;
    Path work;
    Sim sim;

    @BeforeEach
    void setUp() throws IOException {
        spec = tmp.resolve("task.md");
        Files.writeString(spec, "ТЗ: сделать утилиту");
        work = tmp.resolve("proto");
        sim = new Sim();
    }

    int run(String answer) {
        return BatonCli.run(
                new String[] {spec.toString(), work.toString()},
                Sim.answer(answer),
                sim.out,
                sim.integrations());
    }

    // ---------- успех ----------

    @Test
    void successfulRunPassesInStrictOrderWithNonBlockingFindingInReport() {
        sim.plan = new Plan("Шаг 1: создать проект", true, Sim.REQUIRED);
        sim.reviewScript.add(Sim.approve(new Finding("Назвать переменную лучше", false)));

        int code = run("да\n");

        assertEquals(0, code);
        assertEquals(
                List.of(
                        "architect", "environment", "implement",
                        "fingerprint", "checks", "fingerprint",
                        "fingerprint", "review", "fingerprint",
                        "save", "fingerprint"),
                sim.log);
        String out = sim.output();
        assertTrue(out.contains("Шаг 1: создать проект"));
        assertTrue(out.contains("внешнее ревью плана"), "отметка архитектора должна быть показана");
        assertTrue(out.contains("Назвать переменную лучше"));
        assertTrue(out.contains("PASS"));
    }

    @Test
    void noExternalReviewMarkWhenArchitectDidNotSetIt() {
        run("да\n");
        assertFalse(sim.output().contains("внешнее ревью плана"));
    }

    // ---------- приём задания ----------

    @Test
    void missingSpecIsRejectedBeforeArchitect() {
        spec = tmp.resolve("absent.md");
        assertEquals(1, run("да\n"));
        assertEquals(List.of(), sim.log);
    }

    @Test
    void blankSpecIsRejectedBeforeArchitect() throws IOException {
        Files.writeString(spec, "  \n ");
        assertEquals(1, run("да\n"));
        assertEquals(List.of(), sim.log);
    }

    @Test
    void nonEmptyFolderIsRejectedBeforeArchitect() throws IOException {
        Files.createDirectories(work);
        Files.writeString(work.resolve("old.txt"), "старое");
        assertEquals(1, run("да\n"));
        assertEquals(List.of(), sim.log);
        assertEquals("старое", Files.readString(work.resolve("old.txt")));
    }

    @Test
    void existingEmptyFolderIsAccepted() throws IOException {
        Files.createDirectories(work);
        assertEquals(0, run("да\n"));
    }

    // ---------- досрочная остановка до исполнителя ----------

    @Test
    void refusedPlanStopsBeforeExecutor() {
        assertEquals(1, run("нет\n"));
        assertEquals(List.of("architect", "environment"), sim.log);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\n", "может быть\n"})
    void missingOrUnclearApprovalStopsBeforeExecutor(String answer) {
        assertEquals(1, run(answer));
        assertFalse(sim.log.contains("implement"));
    }

    @Test
    void unavailableEnvironmentStopsBeforeExecutor() {
        sim.envProblems = List.of("нет claude CLI");
        assertEquals(1, run("да\n"));
        assertEquals(List.of("architect", "environment"), sim.log);
        assertTrue(sim.output().contains("нет claude CLI"));
    }

    @Test
    void stoppedRunBeforeExecutorLeavesNoFolder() {
        run("нет\n");
        assertFalse(Files.exists(work));
    }

    // ---------- остановка агента ----------

    @ParameterizedTest
    @EnumSource(value = AgentOutcome.Kind.class, names = "DONE", mode = EnumSource.Mode.EXCLUDE)
    void agentStopOnImplementationBlocksNextStages(AgentOutcome.Kind kind) throws IOException {
        sim.executorScript.add(new AgentOutcome(kind, "причина-" + kind));
        assertEquals(1, run("да\n"));
        assertEquals(1, sim.count("implement"));
        assertEquals(0, sim.count("checks"));
        assertEquals(0, sim.count("review"));
        assertEquals(0, sim.count("save"));
        assertTrue(sim.output().contains("причина-" + kind));
        assertTrue(sim.output().contains("ОСТАНОВКА на этапе EXECUTE"));
        assertTrue(Files.exists(work.resolve("partial.txt")), "частичный результат сохраняется");
    }

    @ParameterizedTest
    @EnumSource(value = AgentOutcome.Kind.class, names = "DONE", mode = EnumSource.Mode.EXCLUDE)
    void agentStopOnFixBlocksNextStages(AgentOutcome.Kind kind) {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.executorScript.add(AgentOutcome.done());
        sim.executorScript.add(new AgentOutcome(kind, "причина-" + kind));
        assertEquals(1, run("да\n"));
        assertEquals(1, sim.count("fix"));
        assertEquals(1, sim.count("checks"));
        assertEquals(0, sim.count("review"));
        assertEquals(0, sim.count("save"));
        assertTrue(sim.output().contains("ОСТАНОВКА на этапе FIX"));
    }

    @Test
    void executorWithoutAnswerStopsRun() {
        sim.executorScript.add(new AgentOutcome(null, null));
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("checks"));
    }

    @Test
    void stopMessageNamesStageReasonAndWorkDone() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.executorScript.add(AgentOutcome.done());
        sim.executorScript.add(new AgentOutcome(AgentOutcome.Kind.UNABLE, "нет доступа"));
        run("да\n");
        String out = sim.output();
        assertTrue(out.contains("ОСТАНОВКА"));
        assertTrue(out.contains("нет доступа"));
        assertTrue(out.contains("Выполнено: ") && out.contains("реализация выполнена"),
                "сведения о выполненной работе");
    }

    @Test
    void materialQuestionTellsOwnerToStartNewRunInNewFolder() {
        sim.executorScript.add(new AgentOutcome(AgentOutcome.Kind.QUESTION, "какую БД?"));
        run("да\n");
        assertTrue(sim.output().contains("какую БД?"));
        assertTrue(sim.output().contains("новой или другой пустой папке"));
    }

    // ---------- раунды исправлений ----------

    @Test
    void checkFailureThenReviewBlockersUseTwoRoundsWithOneCallEachAndPass() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.reviewScript.add(Sim.reject("дефект А", "дефект Б"));

        assertEquals(0, run("да\n"));

        assertEquals(
                List.of(
                        "architect", "environment", "implement",
                        "fingerprint", "checks", "fingerprint", "fix",
                        "fingerprint", "checks", "fingerprint",
                        "fingerprint", "review", "fingerprint", "fix",
                        "fingerprint", "checks", "fingerprint",
                        "fingerprint", "review", "fingerprint",
                        "save", "fingerprint"),
                sim.log);
        assertEquals(2, sim.fixCalls.size());
        assertEquals(1, sim.fixCalls.get(0).size());
        assertEquals(Source.CHECK, sim.fixCalls.get(0).get(0).source());
        assertEquals(2, sim.fixCalls.get(1).size(), "оба замечания одним вызовом");
        assertEquals(Source.REVIEW, sim.fixCalls.get(1).get(0).source());
    }

    @Test
    void twoRoundsThenRemainingReviewDefectStopsWithoutThirdFix() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.reviewScript.add(Sim.reject("дефект А", "дефект Б"));
        sim.reviewScript.add(Sim.reject("остался дефект"));

        assertEquals(1, run("да\n"));

        assertEquals(2, sim.count("fix"));
        assertEquals(2, sim.count("review"));
        assertEquals(0, sim.count("save"));
        assertTrue(sim.output().contains("остался дефект"));
        assertFalse(sim.output().contains("PASS"));
    }

    @Test
    void checksFailingAfterSecondFixStopWithoutReview() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.checkScript.add(Sim.failing("unit-tests"));

        assertEquals(1, run("да\n"));

        assertEquals(2, sim.count("fix"));
        assertEquals(3, sim.count("checks"));
        assertEquals(0, sim.count("review"), "после провала проверок ревьюер не вызывается");
    }

    @Test
    void checkFailureAfterSecondFixFollowingReviewStopsWithoutReview() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.checkScript.add(Sim.allPass());
        sim.checkScript.add(Sim.failing("compile"));
        sim.reviewScript.add(Sim.reject("дефект А", "дефект Б"));

        assertEquals(1, run("да\n"));

        assertEquals(2, sim.count("fix"));
        assertEquals(1, sim.count("review"));
        assertEquals(0, sim.count("save"));
    }

    @Test
    void nonBlockingFindingsOfEarlierReviewsStayInReport() {
        sim.reviewScript.add(new Review(Verdict.CHANGES_REQUIRED, "правки", List.of(
                new Finding("блокер", true), new Finding("ранняя мелочь", false))));
        assertEquals(0, run("да\n"));
        assertTrue(sim.output().contains("ранняя мелочь"));
        assertEquals(1, sim.fixCalls.get(0).size());
    }

    @Test
    void stagesAreShownInTerminal() {
        run("да\n");
        String out = sim.output();
        for (String s : List.of("[PLAN]", "[ENVIRONMENT]", "[APPROVAL]", "[EXECUTE]",
                "[CHECKS]", "[REVIEW]", "[SAVE]")) {
            assertTrue(out.contains(s), s);
        }
    }

    @Test
    void reviewerNotCalledAfterCheckFailure() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        run("да\n");
        // первая проверка провалена -> fix -> вторая проходит -> лишь затем ревью
        assertEquals(List.of("fix", "checks", "review"), tail(sim.log, "fix"));
    }

    private static List<String> tail(List<String> log, String from) {
        List<String> filtered = log.stream().filter(s -> !s.equals("fingerprint")).toList();
        return filtered.subList(filtered.indexOf(from), filtered.size() - 1);
    }

    // ---------- недостаточно доказательств ----------

    @Test
    void skippedRequiredCheckExcludesPass() {
        sim.checkScript.add(List.of(
                new CheckResult("compile", Status.PASSED, "ok"),
                new CheckResult("unit-tests", Status.SKIPPED, "пропущено")));
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("review"));
        assertEquals(0, sim.count("fix"));
        assertFalse(sim.output().contains("PASS"));
    }

    @Test
    void missingRequiredCheckResultExcludesPass() {
        sim.checkScript.add(List.of(new CheckResult("compile", Status.PASSED, "ok")));
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("review"));
        assertTrue(sim.output().contains("unit-tests"));
    }

    @Test
    void nullCheckResultsExcludePass() {
        sim.checkScript.add(null);
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("review"));
    }

    @Test
    void missingReviewConclusionExcludesPass() {
        sim.reviewScript.add(null);
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("save"));
    }

    @Test
    void reviewWithoutVerdictExcludesPass() {
        sim.reviewScript.add(new Review(null, "текст", List.of()));
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("save"));
    }

    @Test
    void approvedReviewWithBlockingFindingIsIncorrectAndExcludesPass() {
        sim.reviewScript.add(new Review(
                Verdict.APPROVED, "ок", List.of(new Finding("блокер", true))));
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("fix"));
        assertEquals(0, sim.count("save"));
    }

    @Test
    void rejectionWithoutBlockingFindingIsIncorrectAndExcludesPass() {
        sim.reviewScript.add(new Review(
                Verdict.CHANGES_REQUIRED, "нужны правки", List.of(new Finding("мелочь", false))));
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("fix"));
        assertEquals(0, sim.count("save"));
    }

    @Test
    void blankReviewConclusionExcludesPass() {
        sim.reviewScript.add(new Review(Verdict.APPROVED, " ", List.of()));
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("save"));
    }

    @Test
    void evidenceSaveFailureExcludesPass() {
        sim.storeThrows = true;
        assertEquals(1, run("да\n"));
        assertFalse(sim.output().contains("PASS"));
    }

    @Test
    void missingRunInstructionsExcludePass() {
        sim.receipt = EnumSet.of(Artifact.CHECK_RESULTS, Artifact.REVIEW_CONCLUSION);
        assertEquals(1, run("да\n"));
        assertTrue(sim.output().contains("RUN_INSTRUCTIONS"));
    }

    @Test
    void emptyReceiptExcludesPass() {
        sim.receipt = EnumSet.noneOf(Artifact.class);
        assertEquals(1, run("да\n"));
    }

    @Test
    void fingerprintChangeDuringChecksStopsBeforeReview() {
        sim.fingerprint = n -> n == 2 ? "изменён" : "same";
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("review"));
        assertEquals(0, sim.count("fix"));
        assertEquals(0, sim.count("save"));
    }

    @Test
    void fingerprintChangeAroundReviewStopsBeforePass() {
        sim.fingerprint = n -> n == 4 ? "изменён" : "same";
        assertEquals(1, run("да\n"));
        assertEquals(1, sim.count("review"));
        assertEquals(0, sim.count("save"));
        assertFalse(sim.output().contains("PASS"));
    }

    @Test
    void fingerprintChangeBetweenChecksAndReviewStopsToo() {
        sim.fingerprint = n -> n >= 3 ? "изменён" : "same";
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("save"));
    }

    @Test
    void planRequiredChecksAreShownAtApproval() {
        run("да\n");
        assertTrue(sim.output().contains("compile") && sim.output().contains("unit-tests"));
    }

    @Test
    void checksCannotReplaceRequiredSetFromApprovedPlan() {
        sim.checkScript.add(List.of(new CheckResult("compile", Status.PASSED, "ok")));
        assertEquals(1, run("да\n"));
        assertTrue(sim.output().contains("ОСТАНОВКА на этапе CHECKS"));
        assertEquals(0, sim.count("review"));
        assertEquals(0, sim.count("save"));
    }

    @Test
    void requiredSetStaysFixedInLaterCycles() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.checkScript.add(List.of(new CheckResult("compile", Status.PASSED, "ok")));
        assertEquals(1, run("да\n"));
        assertTrue(sim.output().contains("ОСТАНОВКА на этапе CHECKS"));
        assertEquals(0, sim.count("review"));
        assertEquals(0, sim.count("save"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void planWithoutUsableRequiredChecksStopsBeforeApproval(String id) {
        sim.plan = new Plan("План", false, List.of("compile", id));
        assertEquals(1, run("да\n"));
        assertTrue(sim.output().contains("ОСТАНОВКА на этапе PLAN"));
        assertEquals(0, sim.count("implement"));
    }

    @Test
    void planWithEmptyOrMissingRequiredChecksStops() {
        sim.plan = new Plan("План", false, List.of());
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("implement"));
        sim.plan = new Plan("План", false, null);
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("implement"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void blankFingerprintStopsAtEveryCheckpoint(String blank) {
        for (int point = 1; point <= 5; point++) {
            Sim s = new Sim();
            int p = point;
            s.fingerprint = n -> n == p ? blank : "same";
            int code = BatonCli.run(
                    new String[] {spec.toString(), tmp.resolve("fp" + blank.length() + "-" + p).toString()},
                    Sim.answer("да\n"), s.out, s.integrations());
            assertEquals(1, code, "точка " + p);
            assertFalse(s.output().contains("PASS"), "точка " + p);
            assertTrue(s.output().contains("отпечаток"), "причина понятна, точка " + p);
        }
    }

    @Test
    void nonEmptyFolderMessageSaysSo() throws IOException {
        Files.createDirectories(work);
        Files.writeString(work.resolve("old.txt"), "старое");
        run("да\n");
        assertTrue(sim.output().contains("не пуста"));
        assertFalse(sim.output().contains("недоступна"));
    }

    @Test
    void sourceChangedBySaveExcludesPass() {
        sim.fingerprint = n -> n == 5 ? "изменён сохранением" : "same";
        assertEquals(1, run("да\n"));
        assertEquals(1, sim.count("save"));
        assertFalse(sim.output().contains("PASS"));
    }

    @Test
    void fingerprintFailureStopsRun() {
        sim.fingerprint = n -> {
            throw new IllegalStateException("нет доступа к дереву");
        };
        assertEquals(1, run("да\n"));
        assertEquals(0, sim.count("checks"));
    }

    @Test
    void integrationExceptionStopsRunWithStage() {
        Integrations base = sim.integrations();
        Integrations broken = new Integrations(
                base.architect(), base.environment(), base.executor(),
                (Integrations.Checks) dir -> {
                    throw new IllegalStateException("сбой запуска");
                },
                base.reviewer(), base.fingerprints(), base.evidence());
        int code = BatonCli.run(
                new String[] {spec.toString(), work.toString()},
                Sim.answer("да\n"), sim.out, broken);
        assertEquals(1, code);
        assertTrue(sim.output().contains("сбой запуска"));
        assertEquals(0, sim.count("review"));
    }

    // ---------- сохранность попытки ----------

    @Test
    void rerunInSameFolderIsRejectedBeforeAgentsAndKeepsFilesThenOtherFolderWorks() throws IOException {
        sim.executorScript.add(new AgentOutcome(AgentOutcome.Kind.UNABLE, "стоп"));
        assertEquals(1, run("да\n"));
        assertTrue(Files.exists(work.resolve("partial.txt")));

        sim.log.clear();
        assertEquals(1, run("да\n"));
        assertEquals(List.of(), sim.log, "ни один агент не вызван");
        assertEquals("работа исполнителя", Files.readString(work.resolve("partial.txt")));

        work = tmp.resolve("other");
        assertEquals(0, run("да\n"));
        assertEquals("работа исполнителя", Files.readString(tmp.resolve("proto/partial.txt")));
        assertTrue(Files.exists(work.resolve("partial.txt")));
    }

    // ---------- точка входа без интеграций ----------

    @Test
    void defaultEntryPointReportsIntegrationsUnavailable() {
        int code = BatonCli.run(
                new String[] {spec.toString(), work.toString()},
                Sim.answer("да\n"), sim.out, Integrations.unavailable());
        assertEquals(1, code);
        assertTrue(sim.output().contains("недоступн"));
        assertFalse(Files.exists(work));
    }

    @Test
    void wrongArgumentCountPrintsUsage() {
        int code = BatonCli.run(new String[] {"один"}, Sim.answer(""), sim.out, sim.integrations());
        assertEquals(2, code);
        assertTrue(sim.output().contains("Использование"));
        assertEquals(List.of(), sim.log);
    }
}
