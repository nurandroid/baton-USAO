package baton.pipeline;

import baton.pipeline.Integrations.AgentOutcome;
import baton.pipeline.Integrations.Artifact;
import baton.pipeline.Integrations.Cancelled;
import baton.pipeline.Integrations.PreflightResult;
import baton.pipeline.Integrations.ReviewContext;
import baton.pipeline.Integrations.UnconfirmedTermination;
import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.CheckResult;
import baton.pipeline.Integrations.Cycle;
import baton.pipeline.Integrations.Defect;
import baton.pipeline.Integrations.Evidence;
import baton.pipeline.Integrations.Finding;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.Source;
import baton.pipeline.Integrations.StoppedEvidence;
import baton.pipeline.Integrations.Status;
import baton.pipeline.Integrations.Unavailable;
import baton.pipeline.Integrations.Verdict;
import baton.proc.CancelToken;
import baton.proc.RunLock;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/** Последовательный конвейер одной задачи. */
public final class Pipeline {

    /** Общий лимит исправлений на всю задачу. */
    static final int MAX_FIX_ROUNDS = 2;

    /** Предел таймаута команды из плана. */
    static final java.time.Duration MAX_TIMEOUT = java.time.Duration.ofHours(24);

    private final Integrations in;
    private final BufferedReader input;
    private final PrintStream out;
    private final List<String> work = new ArrayList<>();
    private int fixRounds;
    private boolean dirCreated;
    private Path currentDir;
    private List<CheckCommand> commandsAtStart;
    private final Path lockFile;
    private final CancelToken cancel;
    private RunLock lock;
    private Plan approvedPlan;
    private final List<Cycle> cycles = new ArrayList<>();
    private final List<Integer> reviewCycles = new ArrayList<>();
    private Review lastReview;
    private String lastFingerprint;
    private String reviewedFingerprint;
    private final List<Finding> nonBlocking = new ArrayList<>();

    public Pipeline(Integrations integrations, InputStream input, PrintStream out, Path lockFile) {
        this(integrations, input, out, lockFile, new CancelToken());
    }

    public Pipeline(Integrations integrations, InputStream input, PrintStream out, Path lockFile,
                    CancelToken cancel) {
        this.cancel = cancel;
        this.lockFile = lockFile;
        this.in = integrations;
        this.input = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        this.out = out;
    }

    public RunResult run(Path specFile, Path dir) {
        boolean clean = false;
        currentDir = dir;
        try {
            RunResult result = execute(specFile, dir);
            printReport(result);
            flushCliOutput(dir);
            clean = true;
            return result;
        } catch (Stop stop) {
            out.println("ОСТАНОВКА на этапе " + stop.stage + " (" + stop.stage.title() + "): " + stop.getMessage());
            out.println("Выполнено: " + (work.isEmpty() ? "ничего" : String.join("; ", work)));
            out.println("Итог раундов: использовано исправлений: " + fixRounds + " из " + MAX_FIX_ROUNDS);
            if (dirCreated) {
                out.println("Файлы частичного результата сохранены в папке запуска.");
                saveStopped(dir, stop);
            }
            flushCliOutput(dir);
            clean = true;
            return new RunResult(false, stop.stage, stop.getMessage(), List.copyOf(work));
        } finally {
            finishLock(clean);
        }
    }

    /** Запись ревью — доказательство прогона: при сбое записи прогон останавливается до исправления и PASS. */
    private void saveReviewRecord(Path specFile, String spec, Review review) {
        int cycle = cycles.size();
        reviewCycles.add(cycle);
        try {
            String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(spec.getBytes(StandardCharsets.UTF_8)));
            in.evidence().saveReview(currentDir, new Integrations.ReviewRecord(cycle,
                    specFile.toString(), sha, reviewedFingerprint, review));
        } catch (Exception e) {
            throw new Stop(Stage.REVIEW, "не удалось сохранить запись ревью, цикл " + cycle + ": " + e.getMessage());
        }
    }

    private void flushCliOutput(Path dir) {
        try {
            for (String line : in.evidence().saveCliOutput(dir)) {
                out.println(line);
            }
        } catch (Exception e) {
            out.println("Не удалось сохранить полный вывод CLI: " + e.getMessage());
        }
    }

    private void saveStopped(Path dir, Stop stop) {
        try {
            in.evidence().saveStopped(dir, new StoppedEvidence(approvedPlan, lastFingerprint, List.copyOf(cycles),
                    lastReview, stop.stage, stop.getMessage(), List.copyOf(work)));
        } catch (Exception e) {
            out.println("Не удалось сохранить доказательства остановки: " + e.getMessage());
        }
    }

    private void finishLock(boolean clean) {
        if (lock == null) {
            return;
        }
        if (!clean) {
            lock.markUnconfirmed();
        }
        if (!lock.release()) {
            out.println("Замок оставлен: " + lock.path());
            out.println("Удалите файл вручную только после проверки, что внешних процессов этого прогона,"
                    + " включая дочерние, больше нет. Пока файл существует, новый запуск невозможен.");
        }
    }

    private void acquireLock(Path dir) {
        try {
            lock = RunLock.acquire(lockFile, dir.toString());
        } catch (RunLock.Held held) {
            throw new Stop(Stage.LOCK, held.getMessage());
        } catch (IOException e) {
            throw new Stop(Stage.LOCK, "не удалось занять замок " + lockFile + ": " + e.getMessage());
        }
    }

    private RunResult execute
(Path specFile, Path dir) {
        stage(Stage.INTAKE);
        String spec = readSpec(specFile);
        requireNewOrEmpty(dir);
        try {
            requireOutsideGitRepository(dir);
        } catch (IOException e) {
            throw new Stop(Stage.INTAKE, e.getMessage());
        }

        stage(Stage.LOCK);
        acquireLock(dir);

        stage(Stage.CLI);
        for (String fact : in.preflight().startupFacts()) {
            out.println("  " + fact);
        }
        PreflightResult preflight = call(Stage.CLI, "проверка CLI", () -> in.preflight().check());
        if (preflight == null || preflight.problems() == null) {
            throw new Stop(Stage.CLI, "проверка CLI не вернула результат");
        }
        for (String fact : preflight.facts() == null ? List.<String>of() : preflight.facts()) {
            out.println("  " + fact);
        }
        if (!preflight.problems().isEmpty()) {
            throw new Stop(Stage.CLI, "CLI недоступны: " + String.join("; ", preflight.problems()));
        }
        work.add("CLI проверены");

        stage(Stage.PLAN);
        Plan plan = call(Stage.PLAN, "архитектор", () -> in.architect().plan(spec));
        if (plan == null || plan.text() == null || plan.text().isBlank()) {
            throw new Stop(Stage.PLAN, "архитектор не вернул план");
        }
        validateCommands(plan);
        commandsAtStart = List.copyOf(plan.checks());
        approvedPlan = plan;
        work.add("план получен");

        stage(Stage.ENVIRONMENT);
        List<String> problems = call(Stage.ENVIRONMENT, "проверка окружения", () -> in.environment().problems(plan));
        if (problems == null) {
            throw new Stop(Stage.ENVIRONMENT, "проверка окружения не вернула результат");
        }
        if (!problems.isEmpty()) {
            throw new Stop(Stage.ENVIRONMENT, "окружение недоступно: " + String.join(", ", problems));
        }
        Plan pinned = call(Stage.ENVIRONMENT, "фиксация инструментов хоста", () -> in.environment().pin(plan));
        if (pinned == null) {
            throw new Stop(Stage.ENVIRONMENT, "фиксация инструментов хоста не вернула план");
        }
        validateCommands(pinned);
        commandsAtStart = List.copyOf(pinned.checks());
        approvedPlan = pinned;
        work.add("окружение проверено");

        stage(Stage.APPROVAL);
        out.println("План:");
        out.println(approvedPlan.text());
        out.println("Обязательные проверки (команды):");
        for (CheckCommand c : commandsAtStart) {
            out.println("  " + c.id() + ": " + c.commandLine() + " [таймаут " + c.timeout().toSeconds() + " с]");
        }
        if (approvedPlan.externalReviewRecommended()) {
            out.println("Отметка архитектора: требуется внешнее ревью плана до утверждения.");
        }
        awaitApproval();
        work.add("план утверждён");

        requireNewOrEmpty(dir);
        try {
            Files.createDirectories(dir);
            dirCreated = true;
        } catch (IOException e) {
            throw new Stop(Stage.EXECUTE, "не удалось создать папку: " + e.getMessage());
        }

        stage(Stage.EXECUTE);
        requireDone(Stage.EXECUTE, call(Stage.EXECUTE, "исполнитель", () -> in.executor().implement(dir, spec, approvedPlan)));
        work.add("реализация выполнена");

        List<CheckResult> checks;
        Review review;
        while (true) {
            String before = fingerprint(Stage.CHECKS, dir);
            stage(Stage.CHECKS);
            checks = runChecks(dir);
            if (!before.equals(fingerprint(Stage.CHECKS, dir))) {
                throw new Stop(Stage.CHECKS, "отпечаток исходного дерева изменился во время проверок");
            }
            List<Defect> defects = new ArrayList<>();
            for (CheckResult r : checks) {
                if (r.status() == Status.FAILED) {
                    defects.add(new Defect(Source.CHECK, r.name() + ": " + r.details()));
                }
            }
            if (!defects.isEmpty()) {
                work.add("проверки провалены: " + defects.size());
                fix(dir, defects);
                continue;
            }
            work.add("обязательные проверки пройдены");

            String beforeReview = fingerprint(Stage.REVIEW, dir);
            if (!before.equals(beforeReview)) {
                throw new Stop(Stage.REVIEW, "отпечаток исходного дерева изменился перед ревью");
            }
            reviewedFingerprint = beforeReview;
            lastFingerprint = beforeReview;
            stage(Stage.REVIEW);
            List<CheckResult> reviewChecks = checks;
            review = call(Stage.REVIEW, "ревьюер",
                    () -> in.reviewer().review(dir, new ReviewContext(spec, approvedPlan, reviewChecks)));
            if (!beforeReview.equals(fingerprint(Stage.REVIEW, dir))) {
                throw new Stop(Stage.REVIEW, "отпечаток исходного дерева изменился во время ревью");
            }
            lastReview = review;
            saveReviewRecord(specFile, spec, review);
            validate(review);
            review.findings().stream().filter(f -> !f.blocking()).forEach(nonBlocking::add);
            if (review.verdict() == Verdict.APPROVED) {
                work.add("ревью: положительное заключение");
                break;
            }
            work.add("ревью: блокирующие замечания");
            fix(dir, review.findings().stream()
                    .filter(Finding::blocking)
                    .map(f -> new Defect(Source.REVIEW, f.text()))
                    .toList());
        }

        stage(Stage.SAVE);
        List<Integer> lostRecords;
        try {
            lostRecords = in.evidence().missingReviewRecords(dir, List.copyOf(reviewCycles));
        } catch (Exception e) {
            throw new Stop(Stage.SAVE, "не удалось проверить записи ревью: " + e.getMessage());
        }
        if (!lostRecords.isEmpty()) {
            throw new Stop(Stage.SAVE, "не подтверждены записи ревью, циклы " + lostRecords);
        }
        List<String> report = buildReport(review);
        Evidence evidence = new Evidence(approvedPlan, reviewedFingerprint, List.copyOf(cycles), review, report);
        Set<Artifact> saved = call(Stage.SAVE, "сохранение результатов", () -> in.evidence().save(dir, evidence));
        Set<Artifact> missing = EnumSet.allOf(Artifact.class);
        if (saved != null) {
            missing.removeAll(saved);
        }
        if (!missing.isEmpty()) {
            throw new Stop(Stage.SAVE, "не подтверждено сохранение: " + missing);
        }
        if (!reviewedFingerprint.equals(fingerprint(Stage.SAVE, dir))) {
            throw new Stop(Stage.SAVE, "отпечаток исходного дерева изменился при сохранении результатов");
        }
        if (cancel.isCancelled()) {
            throw new Stop(Stage.SAVE, "отмена владельцем (Ctrl+C) до выдачи PASS");
        }
        work.add("результаты сохранены");
        stage(Stage.DONE);

        return new RunResult(true, Stage.DONE, "PASS", buildReport(review));
    }

    private List<String> buildReport(Review review) {
        List<String> report = new ArrayList<>(work);
        report.add("исправлений использовано: " + fixRounds + " из " + MAX_FIX_ROUNDS);
        report.add("заключение ревью: " + review.conclusion());
        for (Finding f : nonBlocking) {
            report.add("неблокирующее замечание: " + f.text());
        }
        return report;
    }

    private void printReport(RunResult result) {
        out.println("PASS");
        result.report().forEach(line -> out.println(" - " + line));
    }

    private void stage(Stage stage) {
        if (stage != Stage.DONE && cancel.isCancelled()) {
            throw new Stop(stage, "отмена владельцем (Ctrl+C)");
        }
        out.println("[" + stage + "] " + stage.title());
    }

    private String readSpec(Path specFile) {
        String text;
        try {
            text = Files.readString(specFile, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            throw new Stop(Stage.INTAKE, "ТЗ недоступно: " + specFile);
        }
        if (text.isBlank()) {
            throw new Stop(Stage.INTAKE, "ТЗ пустое: " + specFile);
        }
        return text;
    }

    private void validateCommands(Plan plan) {
        List<CheckCommand> cmds = plan.checks();
        String problem = null;
        if (cmds == null || cmds.isEmpty()) {
            problem = "в плане нет команд обязательных проверок";
        } else {
            Set<String> ids = new HashSet<>();
            for (CheckCommand c : cmds) {
                if (c == null || c.id() == null || c.id().isBlank() || !ids.add(c.id())) {
                    problem = "идентификатор команды пуст или повторяется";
                } else if (c.executable() == null || c.executable().isBlank()) {
                    problem = "у команды " + c.id() + " нет исполняемого файла";
                } else if (c.args() == null || c.args().stream().anyMatch(a -> a == null)) {
                    problem = "у команды " + c.id() + " некорректные аргументы";
                } else if (c.timeout() == null || c.timeout().isZero() || c.timeout().isNegative()
                        || c.timeout().compareTo(MAX_TIMEOUT) > 0) {
                    problem = "у команды " + c.id() + " таймаут не задан или больше " + MAX_TIMEOUT.toHours() + " ч";
                }
                if (problem != null) {
                    break;
                }
            }
        }
        if (problem != null) {
            throw new Stop(Stage.PLAN, "некорректный набор обязательных проверок: " + problem);
        }
    }

    private void requireNewOrEmpty(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        if (!Files.isDirectory(dir)) {
            throw new Stop(Stage.INTAKE, "не папка: " + dir);
        }
        boolean empty;
        try (Stream<Path> entries = Files.list(dir)) {
            empty = entries.findAny().isEmpty();
        } catch (IOException | RuntimeException e) {
            throw new Stop(Stage.INTAKE, "папка недоступна: " + dir);
        }
        if (!empty) {
            throw new Stop(Stage.INTAKE, "папка не пуста, запуск отклонён: " + dir);
        }
    }

    static void requireOutsideGitRepository(Path dir) throws IOException {
        for (Path path = dir.toAbsolutePath().normalize(); path != null; path = path.getParent()) {
            rejectGitMarker(path);
            // Ссылка или junction могут вести внутрь репозитория по другому пути.
            Path real;
            try {
                real = path.toRealPath();
            } catch (NoSuchFileException e) {
                continue;
            } catch (IOException e) {
                throw new IOException("не удалось проверить путь " + path + ": " + e.getMessage(), e);
            }
            if (!real.equals(path)) {
                for (Path parent = real; parent != null; parent = parent.getParent()) {
                    rejectGitMarker(parent);
                }
            }
        }
    }

    private static void rejectGitMarker(Path dir) throws IOException {
        Path marker = dir.resolve(".git");
        try {
            Files.readAttributes(marker, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return;
        } catch (IOException e) {
            throw new IOException("не удалось проверить путь " + marker + ": " + e.getMessage(), e);
        }
        throw new IOException("целевая папка внутри Git-репозитория: " + marker);
    }

    private void awaitApproval() {
        out.println("Утвердить план? (да/нет)");
        CompletableFuture<String> answerFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return input.readLine();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }, task -> Thread.ofVirtual().start(task));
        String answer;
        while (true) {
            if (cancel.isCancelled()) {
                throw new Stop(Stage.APPROVAL, "отмена владельцем (Ctrl+C)");
            }
            try {
                answer = answerFuture.get(100, TimeUnit.MILLISECONDS);
                break;
            } catch (TimeoutException e) {
                continue;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Stop(Stage.APPROVAL, "ожидание утверждения прервано");
            } catch (ExecutionException e) {
                throw new Stop(Stage.APPROVAL, "утверждение не получено: " + e.getCause().getMessage());
            }
        }
        if (answer == null) {
            throw new Stop(Stage.APPROVAL, "утверждение не получено");
        }
        String a = answer.strip().toLowerCase(Locale.ROOT);
        if (!(a.equals("да") || a.equals("д") || a.equals("yes") || a.equals("y"))) {
            throw new Stop(Stage.APPROVAL, "план не утверждён");
        }
    }

    private List<CheckResult> runChecks(Path dir) {
        List<CheckCommand> commands = commandsAtStart;
        List<CheckResult> results = call(Stage.CHECKS, "проверки", () -> in.checks().run(dir, commands));
        if (results == null) {
            throw new Stop(Stage.CHECKS, "недостаточно доказательств: нет результатов обязательных проверок");
        }
        List<CheckResult> current = results.stream().filter(r -> r != null).toList();
        cycles.add(new Cycle(cycles.size() + 1, current));
        for (CheckResult r : current) {
            if (r.status() == Status.UNCONFIRMED) {
                lock.markUnconfirmed();
                throw new Stop(Stage.CHECKS, "завершение процессов проверки не подтверждено: " + r.name()
                        + " — " + r.details());
            }
            if (r.status() == Status.ERROR) {
                throw new Stop(Stage.CHECKS, "техническая остановка проверки " + r.name() + ": " + r.details());
            }
        }
        Set<String> notProven = new LinkedHashSet<>();
        for (CheckCommand c : commands) {
            boolean passed = false;
            boolean failed = false;
            for (CheckResult r : current) {
                if (c.id().equals(r.name())) {
                    passed |= r.status() == Status.PASSED;
                    failed |= r.status() == Status.FAILED;
                }
            }
            if (!passed && !failed) {
                notProven.add(c.id());
            }
        }
        if (!notProven.isEmpty()) {
            throw new Stop(Stage.CHECKS,
                    "недостаточно доказательств: проверка пропущена или без результата: " + notProven);
        }
        return current;
    }

    private void validate(Review review) {
        String problem = null;
        if (review == null) {
            problem = "заключение отсутствует";
        } else if (review.verdict() == null) {
            problem = "в заключении нет вердикта";
        } else if (review.conclusion() == null || review.conclusion().isBlank()) {
            problem = "в заключении нет текста";
        } else if (review.findings() == null || review.findings().stream().anyMatch(f -> f == null)) {
            problem = "замечания заключения некорректны";
        } else {
            boolean blocking = review.findings().stream().anyMatch(Finding::blocking);
            if (review.verdict() == Verdict.APPROVED && blocking) {
                problem = "положительное заключение содержит блокирующие замечания";
            } else if (review.verdict() == Verdict.CHANGES_REQUIRED && !blocking) {
                problem = "требуются правки, но блокирующих замечаний нет";
            }
        }
        if (problem != null) {
            throw new Stop(Stage.REVIEW, "недостаточно доказательств: " + problem);
        }
    }

    private void fix(Path dir, List<Defect> defects) {
        if (fixRounds >= MAX_FIX_ROUNDS) {
            throw new Stop(Stage.FIX, "исчерпан лимит исправлений (" + MAX_FIX_ROUNDS + "), остались дефекты: "
                    + defects.stream().map(Defect::description).toList());
        }
        out.println("[" + Stage.FIX + "] раунд " + (fixRounds + 1) + " из " + MAX_FIX_ROUNDS
                + ", дефектов: " + defects.size());
        List<Defect> all = List.copyOf(defects);
        requireDone(Stage.FIX, call(Stage.FIX, "исполнитель", () -> in.executor().fix(dir, all)));
        fixRounds++; // раунд расходуется только после подтверждённого DONE
        work.add("исправление № " + fixRounds + " выполнено");
    }

    private String fingerprint(Stage stage, Path dir) {
        String fp = call(stage, "отпечаток дерева", () -> in.fingerprints().of(dir));
        if (fp == null || fp.isBlank()) {
            throw new Stop(stage, "отпечаток дерева не получен или пуст");
        }
        return fp;
    }

    private void requireDone(Stage stage, AgentOutcome outcome) {
        if (outcome == null || outcome.kind() == null) {
            throw new Stop(stage, "исполнитель не вернул результат");
        }
        String msg = outcome.message() == null ? "" : outcome.message();
        switch (outcome.kind()) {
            case DONE -> { }
            case UNABLE -> throw new Stop(stage, "UNABLE от исполнителя: " + msg);
            case QUESTION -> throw new Stop(stage, "существенный вопрос: " + msg
                    + ". Уточните ТЗ и начните новый запуск в новой или другой пустой папке.");
            case CANCELLED -> throw new Stop(stage, "отмена: " + msg);
            case UNCONFIRMED -> {
                lock.markUnconfirmed();
                throw new Stop(stage, "завершение внешнего вызова не подтверждено: " + msg);
            }
        }
    }

    private interface Call<T> {
        T get() throws Exception;
    }

    private <T> T call(Stage stage, String what, Call<T> call) {
        if (cancel.isCancelled()) {
            throw new Stop(stage, what + ": отмена владельцем (Ctrl+C), вызов не запущен");
        }
        try {
            return call.get();
        } catch (Unavailable e) {
            throw new Stop(stage, e.getMessage());
        } catch (UnconfirmedTermination e) {
            lock.markUnconfirmed();
            throw new Stop(stage, what + ": остановка процессов не подтверждена — " + e.getMessage());
        } catch (Cancelled e) {
            throw new Stop(stage, what + ": отмена владельцем (Ctrl+C)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Stop(stage, what + ": вызов прерван");
        } catch (Exception e) {
            throw new Stop(stage, what + ": сбой — " + e.getMessage());
        }
    }

    private static final class Stop extends RuntimeException {
        private final Stage stage;

        Stop(Stage stage, String message) {
            super(message, null, false, false);
            this.stage = stage;
        }
    }
}
