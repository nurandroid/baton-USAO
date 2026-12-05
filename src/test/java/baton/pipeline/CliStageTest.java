package baton.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import baton.pipeline.Integrations.AgentOutcome;
import baton.pipeline.Integrations.Cancelled;
import baton.pipeline.Integrations.PreflightResult;
import baton.pipeline.Integrations.ReviewContext;
import baton.pipeline.Integrations.UnconfirmedTermination;
import baton.proc.CancelToken;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Этап проверки CLI, порядок замка, отмена и неподтверждённая остановка любой роли. */
class CliStageTest {

    @TempDir
    Path tmp;

    Path spec;
    Path work;
    Path lock;
    Sim sim;
    CancelToken cancel;

    @BeforeEach
    void setUp() throws IOException {
        spec = tmp.resolve("task.md");
        Files.writeString(spec, "ТЗ: сделать утилиту");
        work = tmp.resolve("proto");
        lock = tmp.resolve("baton.lock");
        sim = new Sim();
        cancel = new CancelToken();
    }

    int run(Integrations in, java.io.InputStream answer) {
        return BatonCli.run(new String[] {spec.toString(), work.toString()}, answer, sim.out, in, lock, cancel);
    }

    int run(Integrations in) {
        return run(in, Sim.answer("да\n"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void targetInsideGitRepositoryIsRejectedBeforeLockAndCli(boolean worktree) throws IOException {
        Path repo = Files.createDirectory(tmp.resolve("repo"));
        Path git = repo.resolve(".git");
        if (worktree) {
            Files.writeString(git, "gitdir: ../main/.git/worktrees/linked\n");
            work = Files.createDirectory(repo.resolve("empty"));
        } else {
            Files.createDirectory(git);
            work = repo.resolve("missing-parent/proto");
        }
        Integrations in = failing("preflight", new IOException("CLI не должен вызываться"));

        assertEquals(1, run(in));
        assertGitRejection(git);
        try (var entries = Files.list(repo)) {
            assertEquals(worktree ? List.of(".git", "empty") : List.of(".git"),
                    entries.map(path -> path.getFileName().toString()).sorted().toList());
        }
        if (worktree) {
            try (var entries = Files.list(work)) {
                assertEquals(0, entries.count());
            }
        } else {
            assertFalse(Files.exists(work.getParent()));
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void targetBelowJunctionIntoGitRepositoryIsRejected() throws Exception {
        Path repo = Files.createDirectory(tmp.resolve("repo"));
        Path git = Files.createDirectory(repo.resolve(".git"));
        Path subdirectory = Files.createDirectory(repo.resolve("subdirectory"));
        Path junction = tmp.resolve("junction");
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J",
                junction.toString(), subdirectory.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assumeTrue(process.waitFor() == 0, "junction не создана");

        try {
            work = junction.resolve("proto");
            assertEquals(1, run(failing("preflight", new IOException("CLI не должен вызываться"))));
            assertGitRejection(git);
            try (var entries = Files.list(subdirectory)) {
                assertEquals(0, entries.count());
            }
        } finally {
            Files.delete(junction);
        }
    }

    private void assertGitRejection(Path git) throws IOException {
        String output = sim.output();
        String reason = ": целевая папка внутри Git-репозитория: ";
        String diagnostic = output.lines()
                .filter(line -> line.startsWith("ОСТАНОВКА на этапе INTAKE ") && line.contains(reason))
                .findFirst().orElseThrow(() -> new AssertionError(output));
        Path reported = Path.of(diagnostic.substring(diagnostic.indexOf(reason) + reason.length()));
        assertEquals(git.toRealPath(), reported.toRealPath(), output);
        assertFalse(output.contains("[LOCK]") || output.contains("[CLI]"), output);
        assertTrue(sim.log.isEmpty(), sim.log.toString());
        assertFalse(Files.exists(lock));
    }

    /** Заменяет одну роль исключением; прочие роли — имитации Sim. */
    Integrations failing(String role, Exception e) {
        Integrations b = sim.integrations();
        return new Integrations(
                role.equals("architect") ? spec -> {
                    sim.log.add("architect");
                    throw e;
                } : b.architect(),
                role.equals("environment") ? plan -> {
                    sim.log.add("environment");
                    throw e;
                } : b.environment(),
                role.equals("executor") ? new Integrations.Executor() {
                    @Override
                    public AgentOutcome implement(Path dir, String s, Integrations.Plan p) throws Exception {
                        sim.log.add("implement");
                        throw e;
                    }

                    @Override
                    public AgentOutcome fix(Path dir, List<Integrations.Defect> d) throws Exception {
                        throw e;
                    }
                } : b.executor(),
                b.checks(),
                role.equals("reviewer") ? dir -> {
                    sim.log.add("review");
                    throw e;
                } : b.reviewer(),
                b.fingerprints(),
                b.evidence(),
                role.equals("preflight") ? () -> {
                    sim.log.add("preflight");
                    throw e;
                } : b.preflight());
    }

    @Test
    void preflightRunsUnderLockAfterIntakeAndBeforeArchitect() {
        Integrations b = sim.integrations();
        boolean[] lockHeld = new boolean[1];
        Integrations in = new Integrations(b.architect(), b.environment(), b.executor(), b.checks(), b.reviewer(),
                b.fingerprints(), b.evidence(), () -> {
                    sim.log.add("preflight");
                    lockHeld[0] = Files.exists(lock);
                    return new PreflightResult(List.of(), List.of("codex-cli 9.9.9", "claude 8.8.8"));
                });
        assertEquals(0, run(in), sim.output());
        assertTrue(lockHeld[0], "замок занят до проверок CLI");
        assertEquals("preflight", sim.log.get(0));
        assertEquals("architect", sim.log.get(1));
        assertTrue(sim.output().contains("codex-cli 9.9.9") && sim.output().contains("claude 8.8.8"));
        assertTrue(sim.output().indexOf("[LOCK]") < sim.output().indexOf("[CLI]"));
        assertTrue(sim.output().indexOf("[CLI]") < sim.output().indexOf("[PLAN]"));
    }

    @Test
    void preflightProblemsStopBeforeArchitectAndReleaseLock() {
        Integrations b = sim.integrations();
        Integrations in = new Integrations(b.architect(), b.environment(), b.executor(), b.checks(), b.reviewer(),
                b.fingerprints(), b.evidence(),
                () -> new PreflightResult(List.of("задан API-ключ OPENAI_API_KEY"), List.of()));
        assertEquals(1, run(in));
        assertTrue(sim.output().contains("ОСТАНОВКА на этапе CLI"));
        assertTrue(sim.output().contains("OPENAI_API_KEY"));
        assertEquals(List.of(), sim.log, "архитектор не вызывался");
        assertFalse(Files.exists(lock));
    }

    @ParameterizedTest
    @ValueSource(strings = {"preflight", "architect", "environment", "executor", "reviewer"})
    void unconfirmedTerminationOfAnyRoleKeepsLockAndReportsPath(String role) {
        assertEquals(1, run(failing(role, new UnconfirmedTermination("процессы живы: [42]"))), sim.output());
        assertTrue(Files.exists(lock), role);
        assertTrue(sim.output().contains("Замок оставлен: " + lock), sim.output());
        assertTrue(sim.output().contains("не подтверждена") || sim.output().contains("не подтверждено"),
                sim.output());
        assertEquals(0, sim.count("save"));
        Sim second = new Sim();
        assertEquals(1, BatonCli.run(new String[] {spec.toString(), tmp.resolve("other").toString()},
                Sim.answer("да\n"), second.out, second.integrations(), lock));
        assertEquals(List.of(), second.log, "второй экземпляр отклонён до первого внешнего вызова");
    }

    @ParameterizedTest
    @ValueSource(strings = {"preflight", "architect", "environment", "executor", "reviewer"})
    void cancelledCallOfAnyRoleStopsRunAndReleasesConfirmedLock(String role) {
        assertEquals(1, run(failing(role, new Cancelled())), sim.output());
        assertTrue(sim.output().contains("отмена"), sim.output());
        assertFalse(Files.exists(lock), role);
        assertEquals(0, sim.count("save"));
    }

    @Test
    void cancelDuringImplementationStopsTransitionsToNextStage() {
        sim.duringImplement = cancel::cancel;
        assertEquals(1, run(sim.integrations()), sim.output());
        assertEquals(0, sim.count("checks"));
        assertEquals(0, sim.count("review"));
        assertTrue(sim.output().contains("отмена"));
        assertFalse(Files.exists(lock));
    }

    @Test
    void cancelWhileWaitingForApprovalStopsBeforeExecutor() throws Exception {
        PipedOutputStream feed = new PipedOutputStream();
        PipedInputStream silence = new PipedInputStream(feed);
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            cancel.cancel();
        });
        assertEquals(1, run(sim.integrations(), silence), sim.output());
        assertEquals(0, sim.count("implement"));
        assertTrue(sim.output().contains("отмена"));
        assertFalse(Files.exists(lock));
        feed.close();
    }

    @Test
    void reviewerReceivesSpecApprovedPlanAndLatestCheckResults() {
        List<ReviewContext> seen = new ArrayList<>();
        Integrations b = sim.integrations();
        Integrations.Reviewer reviewer = new Integrations.Reviewer() {
            @Override
            public Integrations.Review review(Path dir) {
                throw new IllegalStateException("нужен контекст");
            }

            @Override
            public Integrations.Review review(Path dir, ReviewContext ctx) {
                seen.add(ctx);
                return Sim.approve();
            }
        };
        sim.checkScript.add(Sim.failing("unit-tests"));
        Integrations in = new Integrations(b.architect(), b.environment(), b.executor(), b.checks(), reviewer,
                b.fingerprints(), b.evidence(), b.preflight());
        assertEquals(0, run(in), sim.output());
        assertEquals(1, seen.size());
        assertTrue(seen.get(0).spec().contains("ТЗ: сделать утилиту"));
        assertEquals(sim.plan, seen.get(0).plan());
        assertTrue(seen.get(0).checks().stream().allMatch(r -> r.status() == Integrations.Status.PASSED),
                "передаются результаты текущей версии, а не провального цикла");
    }

    // ---------- 2б, доработка: отмена, раунды ----------

    @Test
    void cancelDuringSaveBlocksPass() {
        sim.duringSave = cancel::cancel;
        assertEquals(1, run(sim.integrations()), sim.output());
        assertFalse(sim.output().contains("PASS\n"), sim.output());
        assertTrue(sim.output().contains("отмена"), sim.output());
        assertFalse(Files.exists(lock), "остановка подтверждена — замок снят");
    }

    @Test
    void cancelBeforeAnyExternalCallPreventsIt() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.duringImplement = cancel::cancel;
        assertEquals(1, run(sim.integrations()), sim.output());
        assertEquals(0, sim.count("checks"), "после отмены новые внешние вызовы не запускаются");
        assertEquals(0, sim.count("fix"));
        assertEquals(0, sim.count("fingerprint"));
    }

    @Test
    void fixRoundIsCountedOnlyAfterConfirmedDone() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        assertEquals(0, run(sim.integrations()), sim.output());
        assertTrue(sim.output().contains("исправлений использовано: 1 из 2"), sim.output());
    }

    @Test
    void technicalFailureOnFixKeepsRoundCounter() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.fixFailure = new IllegalStateException("сбой исполнителя");
        assertEquals(1, run(sim.integrations()), sim.output());
        assertTrue(sim.output().contains("ОСТАНОВКА на этапе FIX"), sim.output());
        assertTrue(sim.output().contains("использовано исправлений: 0 из 2"), sim.output());
        assertFalse(sim.output().contains("исправление № 1"));
    }

    @Test
    void unableOnFixKeepsRoundCounter() {
        sim.checkScript.add(Sim.failing("unit-tests"));
        sim.executorScript.add(AgentOutcome.done());
        sim.executorScript.add(new AgentOutcome(AgentOutcome.Kind.UNABLE, "лимит"));
        assertEquals(1, run(sim.integrations()), sim.output());
        assertTrue(sim.output().contains("использовано исправлений: 0 из 2"), sim.output());
    }

    @Test
    void pinnedPlanIsShownApprovedExecutedAndSavedAfterEnvironmentCheck() {
        Integrations b = sim.integrations();
        List<String> order = new ArrayList<>();
        List<List<Integrations.CheckCommand>> seen = new ArrayList<>();
        Integrations.Environment env = new Integrations.Environment() {
            @Override
            public List<String> problems(Integrations.Plan plan) {
                order.add("problems");
                return List.of();
            }

            @Override
            public Integrations.Plan pin(Integrations.Plan plan) {
                order.add("pin");
                List<Integrations.CheckCommand> pinned = plan.checks().stream()
                        .map(c -> new Integrations.CheckCommand(c.id(), "C:\\host\\" + c.executable(), c.args(),
                                c.timeout())).toList();
                return new Integrations.Plan(plan.text(), plan.externalReviewRecommended(), pinned);
            }
        };
        Integrations in = new Integrations(b.architect(), env, b.executor(), (dir, commands) -> {
            seen.add(commands);
            return Sim.allPass();
        }, b.reviewer(), b.fingerprints(), b.evidence(), b.preflight());
        assertEquals(0, run(in), sim.output());
        assertEquals(List.of("problems", "pin"), order);
        assertTrue(sim.output().contains("C:\\host\\tool-compile verify"), sim.output());
        assertEquals("C:\\host\\tool-compile", seen.get(0).get(0).executable());
        assertEquals("C:\\host\\tool-compile", sim.savedEvidence.get(0).plan().checks().get(0).executable());
    }
}
