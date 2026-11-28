package baton.pipeline;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/** Внешние зависимости конвейера. На этапе 1 их подменяют имитации. */
public record Integrations(
        Architect architect,
        Environment environment,
        Executor executor,
        Checks checks,
        Reviewer reviewer,
        Fingerprints fingerprints,
        EvidenceStore evidence) {

    public interface Architect {
        Plan plan(String spec) throws Exception;
    }

    public interface Environment {
        /** Пустой список — окружение готово; иначе перечень причин недоступности. */
        List<String> problems(Plan plan) throws Exception;
    }

    public interface Executor {
        AgentOutcome implement(Path dir, String spec, Plan plan) throws Exception;

        /** Один вызов получает все собранные дефекты. */
        AgentOutcome fix(Path dir, List<Defect> defects) throws Exception;
    }

    public interface Checks {
        /** Запускает проверки; набор обязательных берётся из утверждённого плана. */
        List<CheckResult> run(Path dir) throws Exception;
    }

    public interface Reviewer {
        Review review(Path dir) throws Exception;
    }

    public interface Fingerprints {
        /** Отпечаток исходного дерева. */
        String of(Path dir) throws Exception;
    }

    public interface EvidenceStore {
        /** Возвращает подтверждённо сохранённые результаты. */
        Set<Artifact> save(Path dir, Evidence evidence) throws Exception;
    }

    public record Plan(String text, boolean externalReviewRecommended, List<String> requiredChecks) {
    }

    public record AgentOutcome(Kind kind, String message) {
        public enum Kind { DONE, UNABLE, QUESTION, CANCELLED, UNCONFIRMED }

        public static AgentOutcome done() {
            return new AgentOutcome(Kind.DONE, "");
        }
    }

    public enum Source { CHECK, REVIEW }

    public record Defect(Source source, String description) {
    }

    public enum Status { PASSED, FAILED, SKIPPED }

    public record CheckResult(String name, Status status, String details) {
    }

    public enum Verdict { APPROVED, CHANGES_REQUIRED }

    public record Finding(String text, boolean blocking) {
    }

    public record Review(Verdict verdict, String conclusion, List<Finding> findings) {
    }

    public enum Artifact { CHECK_RESULTS, REVIEW_CONCLUSION, RUN_INSTRUCTIONS }

    public record Evidence(List<CheckResult> checks, Review review) {
    }

    /** Интеграция не подключена. */
    public static final class Unavailable extends RuntimeException {
        public Unavailable(String name) {
            super("интеграция «" + name + "» недоступна: не подключена");
        }
    }

    /** Набор для обычной точки входа: ни одна интеграция не подключена. */
    public static Integrations unavailable() {
        return new Integrations(
                spec -> {
                    throw new Unavailable("архитектор");
                },
                plan -> {
                    throw new Unavailable("проверка окружения");
                },
                new Executor() {
                    @Override
                    public AgentOutcome implement(Path dir, String spec, Plan plan) {
                        throw new Unavailable("исполнитель");
                    }

                    @Override
                    public AgentOutcome fix(Path dir, List<Defect> defects) {
                        throw new Unavailable("исполнитель");
                    }
                },
                (Checks) dir -> {
                    throw new Unavailable("проверки");
                },
                dir -> {
                    throw new Unavailable("ревьюер");
                },
                dir -> {
                    throw new Unavailable("отпечатки дерева");
                },
                (dir, evidence) -> {
                    throw new Unavailable("сохранение результатов");
                });
    }
}
