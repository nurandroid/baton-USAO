package baton.pipeline;

import baton.pipeline.Integrations.AgentOutcome;
import baton.pipeline.Integrations.Artifact;
import baton.pipeline.Integrations.CheckResult;
import baton.pipeline.Integrations.Defect;
import baton.pipeline.Integrations.Evidence;
import baton.pipeline.Integrations.Finding;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.Verdict;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedList;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;

/** Имитации всех интеграций; пишут журнал вызовов, сценарий задаётся очередями. */
final class Sim {

    static final List<String> REQUIRED = List.of("compile", "unit-tests");
    static final List<Integrations.CheckCommand> COMMANDS = REQUIRED.stream().map(Sim::cmd).toList();

    static Integrations.CheckCommand cmd(String id) {
        return new Integrations.CheckCommand(id, "tool-" + id, List.of("verify"), java.time.Duration.ofSeconds(30));
    }

    final List<String> log = new ArrayList<>();
    final List<List<Defect>> fixCalls = new ArrayList<>();

    Plan plan = new Plan("Шаг 1: создать проект", false, COMMANDS);
    List<String> envProblems = List.of();
    final Deque<AgentOutcome> executorScript = new LinkedList<>();
    final Deque<List<CheckResult>> checkScript = new LinkedList<>();
    final Deque<Review> reviewScript = new LinkedList<>();
    IntFunction<String> fingerprint = n -> "same";
    Set<Artifact> receipt = EnumSet.allOf(Artifact.class);
    boolean storeThrows;
    int fingerprintCalls;
    final List<Integrations.StoppedEvidence> stoppedCalls = new ArrayList<>();
    final List<Evidence> savedEvidence = new ArrayList<>();
    Runnable duringImplement = () -> { };
    Runnable duringSave = () -> { };
    RuntimeException fixFailure;

    final ByteArrayOutputStream outBuffer = new ByteArrayOutputStream();
    final PrintStream out = new PrintStream(outBuffer, true, StandardCharsets.UTF_8);

    static List<CheckResult> allPass() {
        return REQUIRED.stream()
                .map(n -> new CheckResult(n, Integrations.Status.PASSED, "ok"))
                .toList();
    }

    static List<CheckResult> failing(String name) {
        return REQUIRED.stream()
                .map(n -> n.equals(name)
                        ? new CheckResult(n, Integrations.Status.FAILED, "красный: " + n)
                        : new CheckResult(n, Integrations.Status.PASSED, "ok"))
                .toList();
    }

    static Review approve(Finding... findings) {
        return new Review(Verdict.APPROVED, "Заключение: можно принимать", List.of(findings));
    }

    static Review reject(String... blocking) {
        List<Finding> fs = new ArrayList<>();
        for (String b : blocking) {
            fs.add(new Finding(b, true));
        }
        return new Review(Verdict.CHANGES_REQUIRED, "Заключение: нужны правки", fs);
    }

    Integrations integrations() {
        return new Integrations(
                spec -> {
                    log.add("architect");
                    return plan;
                },
                p -> {
                    log.add("environment");
                    return envProblems;
                },
                new Integrations.Executor() {
                    @Override
                    public AgentOutcome implement(Path dir, String spec, Plan p) throws IOException {
                        log.add("implement");
                        duringImplement.run();
                        Files.writeString(dir.resolve("partial.txt"), "работа исполнителя");
                        return executorScript.isEmpty() ? AgentOutcome.done() : executorScript.poll();
                    }

                    @Override
                    public AgentOutcome fix(Path dir, List<Defect> defects) {
                        log.add("fix");
                        if (fixFailure != null) {
                            throw fixFailure;
                        }
                        fixCalls.add(defects);
                        return executorScript.isEmpty() ? AgentOutcome.done() : executorScript.poll();
                    }
                },
                (dir, commands) -> {
                    log.add("checks");
                    return checkScript.isEmpty() ? allPass() : checkScript.poll();
                },
                dir -> {
                    log.add("review");
                    return reviewScript.isEmpty() ? approve() : reviewScript.poll();
                },
                dir -> {
                    log.add("fingerprint");
                    return fingerprint.apply(++fingerprintCalls);
                },
                new Integrations.EvidenceStore() {
                    @Override
                    public Set<Artifact> save(Path dir, Evidence evidence) throws IOException {
                        log.add("save");
                        savedEvidence.add(evidence);
                        duringSave.run();
                        if (storeThrows) {
                            throw new IOException("диск недоступен");
                        }
                        return receipt;
                    }

                    @Override
                    public void saveStopped(Path dir, Integrations.StoppedEvidence stopped) {
                        log.add("saveStopped");
                        stoppedCalls.add(stopped);
                    }
                },
                () -> new Integrations.PreflightResult(List.of(), List.of()));
    }

    int count(String call) {
        return (int) log.stream().filter(call::equals).count();
    }

    String output() {
        return outBuffer.toString(StandardCharsets.UTF_8);
    }

    static ByteArrayInputStream answer(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
