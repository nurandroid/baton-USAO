package baton.pipeline;

import java.nio.file.Path;
import java.time.Duration;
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
        EvidenceStore evidence,
        Preflight preflight) {

    /** Совместимый конструктор: без проверки CLI. */
    public Integrations(Architect architect, Environment environment, Executor executor, Checks checks,
                        Reviewer reviewer, Fingerprints fingerprints, EvidenceStore evidence) {
        this(architect, environment, executor, checks, reviewer, fingerprints, evidence,
                () -> new PreflightResult(List.of(), List.of()));
    }

    /** Проверка CLI под замком до вызова архитектора: версии, вход через подписку, отсутствие API-ключей. */
    public interface Preflight {
        /** Сведения для показа владельцу при старте, до любых внешних вызовов (процессы не запускаются). */
        default List<String> startupFacts() {
            return List.of();
        }

        PreflightResult check() throws Exception;
    }

    public record PreflightResult(List<String> problems, List<String> facts) {
    }

    /** Контекст ревью: ТЗ, утверждённый план и результаты проверок текущей версии. */
    public record ReviewContext(String spec, Plan plan, List<CheckResult> checks) {
    }

    /** Остановка дерева процессов внешнего вызова не подтверждена. */
    public static final class UnconfirmedTermination extends Exception {
        public UnconfirmedTermination(String message) {
            super(message);
        }
    }

    /** Внешний вызов прерван отменой владельца. */
    public static final class Cancelled extends Exception {
        public Cancelled() {
            super("отмена владельцем");
        }
    }

    public interface Architect {
        Plan plan(String spec) throws Exception;
    }

    public interface Environment {
        /** Пустой список — окружение готово; иначе перечень причин недоступности. */
        List<String> problems(Plan plan) throws Exception;

        /**
         * Фиксирует инструменты хоста по абсолютным путям проверенных файлов; показывается владельцу в плане и
         * используется во всех циклах. По умолчанию план не меняется.
         */
        default Plan pin(Plan plan) throws Exception {
            return plan;
        }
    }

    public interface Executor {
        AgentOutcome implement(Path dir, String spec, Plan plan) throws Exception;

        /** Один вызов получает все собранные дефекты. */
        AgentOutcome fix(Path dir, List<Defect> defects) throws Exception;
    }

    public interface Checks {
        /**
         * Выполняет утверждённые командами плана проверки в свежей копии. По каждой команде
         * должен вернуться результат; не выполненная команда отмечается как SKIPPED.
         */
        List<CheckResult> run(Path dir, List<CheckCommand> commands) throws Exception;
    }

    public interface Reviewer {
        Review review(Path dir) throws Exception;

        /** Ревью с контекстом; по умолчанию контекст не нужен. */
        default Review review(Path dir, ReviewContext context) throws Exception {
            return review(dir);
        }
    }

    public interface Fingerprints {
        /** Отпечаток исходного дерева. */
        String of(Path dir) throws Exception;
    }

    public interface EvidenceStore {
        /** Возвращает подтверждённо сохранённые результаты. */
        Set<Artifact> save(Path dir, Evidence evidence) throws Exception;

        /** Сохраняет выполненную работу, журналы и причину остановки. */
        default void saveStopped(Path dir, StoppedEvidence stopped) throws Exception {
        }

        /** Сохраняет вердикт и все замечания полученного ревью сразу после его получения. */
        default void saveReview(Path dir, ReviewRecord record) throws Exception {
        }

        /** Возвращает циклы, для которых запись ревью на диске отсутствует. По умолчанию пропусков нет. */
        default List<Integer> missingReviewRecords(Path dir, java.util.Collection<Integer> cycles)
                throws Exception {
            return List.of();
        }

        /**
         * Сохраняет полный stdout и stderr вызовов CLI, закончившихся сбоем, и освобождает временные файлы
         * захвата. Не создаёт целевую папку. Возвращает строки для терминала; не бросает исключений.
         */
        default List<String> saveCliOutput(Path dir) {
            return List.of();
        }
    }

    /** Ревью одного цикла с привязкой к ТЗ и проверенному отпечатку прототипа. */
    public record ReviewRecord(int cycle, String specFile, String specSha256, String fingerprint, Review review) {
    }

    /** Команда обязательной проверки из утверждённого плана; успех — только код 0. */
    public record CheckCommand(String id, String executable, List<String> args, Duration timeout) {
        /** Список аргументов копируется: утверждённая команда неизменяема. */
        public CheckCommand {
            args = args == null ? null : List.copyOf(args);
        }

        /** Однозначная запись: аргумент с пробелом или кавычкой берётся в кавычки. */
        public String commandLine() {
            StringBuilder sb = new StringBuilder(quote(executable));
            if (args != null) {
                for (String a : args) {
                    sb.append(' ').append(quote(a));
                }
            }
            return sb.toString();
        }

        private static String quote(String a) {
            boolean plain = !a.isEmpty() && a.chars().noneMatch(c -> Character.isWhitespace(c) || c == '"');
            return plain ? a : '"' + a.replace("\"", "\\\"") + '"';
        }
    }

    public record Plan(String text, boolean externalReviewRecommended, List<CheckCommand> checks) {
        public Plan {
            checks = checks == null ? null : List.copyOf(checks);
        }
    }

    /** Результаты проверок одного цикла (нумерация с 1). */
    public record Cycle(int number, List<CheckResult> results) {
        public Cycle {
            results = List.copyOf(results);
        }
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

    /**
     * PASSED — код 0; FAILED — ненулевой код завершившейся команды (дефект); SKIPPED — не выполнена;
     * ERROR — сбой запуска, таймаут или повреждение исходных элементов копии (техническая остановка);
     * UNCONFIRMED — остановка процессов не подтверждена.
     */
    public enum Status { PASSED, FAILED, SKIPPED, ERROR, UNCONFIRMED }

    public record CheckResult(String name, Status status, String details, String command, Integer exitCode,
                              String stdout, String stderr) {
        public CheckResult(String name, Status status, String details) {
            this(name, status, details, null, null, "", "");
        }
    }

    public enum Verdict { APPROVED, CHANGES_REQUIRED }

    public record Finding(String text, boolean blocking) {
    }

    public record Review(Verdict verdict, String conclusion, List<Finding> findings) {
    }

    public enum Artifact { CHECK_RESULTS, REVIEW_CONCLUSION, RUN_INSTRUCTIONS }

    /** Результаты для сохранения перед PASS. */
    public record Evidence(Plan plan, String fingerprint, List<Cycle> cycles, Review review,
                           List<String> report) {
    }

    /** Результаты остановленного запуска; отсутствующее значение — null. */
    public record StoppedEvidence(Plan plan, String fingerprint, List<Cycle> cycles, Review review,
                                  Stage stage, String reason, List<String> work) {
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
                (Checks) (dir, commands) -> {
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
