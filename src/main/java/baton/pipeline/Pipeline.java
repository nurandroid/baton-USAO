package baton.pipeline;

import baton.pipeline.Integrations.AgentOutcome;
import baton.pipeline.Integrations.Artifact;
import baton.pipeline.Integrations.CheckResult;
import baton.pipeline.Integrations.Defect;
import baton.pipeline.Integrations.Evidence;
import baton.pipeline.Integrations.Finding;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.Source;
import baton.pipeline.Integrations.Status;
import baton.pipeline.Integrations.Unavailable;
import baton.pipeline.Integrations.Verdict;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/** Последовательный конвейер одной задачи. */
public final class Pipeline {

    /** Общий лимит исправлений на всю задачу. */
    static final int MAX_FIX_ROUNDS = 2;

    private final Integrations in;
    private final BufferedReader input;
    private final PrintStream out;
    private final List<String> work = new ArrayList<>();
    private int fixRounds;
    private boolean dirCreated;
    private List<String> requiredAtStart;
    private String reviewedFingerprint;
    private final List<Finding> nonBlocking = new ArrayList<>();

    public Pipeline(Integrations integrations, InputStream input, PrintStream out) {
        this.in = integrations;
        this.input = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        this.out = out;
    }

    public RunResult run(Path specFile, Path dir) {
        try {
            RunResult result = execute(specFile, dir);
            printReport(result);
            return result;
        } catch (Stop stop) {
            out.println("ОСТАНОВКА на этапе " + stop.stage + " (" + stop.stage.title() + "): " + stop.getMessage());
            out.println("Выполнено: " + (work.isEmpty() ? "ничего" : String.join("; ", work)));
            if (dirCreated) {
                out.println("Файлы частичного результата сохранены в папке запуска.");
            }
            return new RunResult(false, stop.stage, stop.getMessage(), List.copyOf(work));
        }
    }

    private RunResult execute(Path specFile, Path dir) {
        stage(Stage.INTAKE);
        String spec = readSpec(specFile);
        requireNewOrEmpty(dir);

        stage(Stage.PLAN);
        Plan plan = call(Stage.PLAN, "архитектор", () -> in.architect().plan(spec));
        if (plan == null || plan.text() == null || plan.text().isBlank()) {
            throw new Stop(Stage.PLAN, "архитектор не вернул план");
        }
        validateRequiredChecks(plan);
        requiredAtStart = List.copyOf(plan.requiredChecks());
        work.add("план получен");

        stage(Stage.ENVIRONMENT);
        List<String> problems = call(Stage.ENVIRONMENT, "проверка окружения", () -> in.environment().problems(plan));
        if (problems == null) {
            throw new Stop(Stage.ENVIRONMENT, "проверка окружения не вернула результат");
        }
        if (!problems.isEmpty()) {
            throw new Stop(Stage.ENVIRONMENT, "окружение недоступно: " + String.join(", ", problems));
        }
        work.add("окружение проверено");

        stage(Stage.APPROVAL);
        out.println("План:");
        out.println(plan.text());
        out.println("Обязательные проверки: " + String.join(", ", requiredAtStart));
        if (plan.externalReviewRecommended()) {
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
        requireDone(Stage.EXECUTE, call(Stage.EXECUTE, "исполнитель", () -> in.executor().implement(dir, spec, plan)));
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
            stage(Stage.REVIEW);
            review = call(Stage.REVIEW, "ревьюер", () -> in.reviewer().review(dir));
            if (!beforeReview.equals(fingerprint(Stage.REVIEW, dir))) {
                throw new Stop(Stage.REVIEW, "отпечаток исходного дерева изменился во время ревью");
            }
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
        Evidence evidence = new Evidence(checks, review);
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
        work.add("результаты сохранены");
        stage(Stage.DONE);

        List<String> report = new ArrayList<>(work);
        report.add("исправлений использовано: " + fixRounds + " из " + MAX_FIX_ROUNDS);
        report.add("заключение ревью: " + review.conclusion());
        for (Finding f : nonBlocking) {
            report.add("неблокирующее замечание: " + f.text());
        }
        return new RunResult(true, Stage.DONE, "PASS", report);
    }

    private void printReport(RunResult result) {
        out.println("PASS");
        result.report().forEach(line -> out.println(" - " + line));
    }

    private void stage(Stage stage) {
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

    private void validateRequiredChecks(Plan plan) {
        List<String> ids = plan.requiredChecks();
        if (ids == null || ids.isEmpty() || ids.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new Stop(Stage.PLAN, "в плане нет корректного набора обязательных проверок");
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

    private void awaitApproval() {
        String answer;
        try {
            out.println("Утвердить план? (да/нет)");
            answer = input.readLine();
        } catch (IOException e) {
            throw new Stop(Stage.APPROVAL, "утверждение не получено: " + e.getMessage());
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
        List<String> required = requiredAtStart;
        List<CheckResult> results = call(Stage.CHECKS, "проверки", () -> in.checks().run(dir));
        if (required == null || required.isEmpty() || results == null) {
            throw new Stop(Stage.CHECKS, "недостаточно доказательств: нет результатов обязательных проверок");
        }
        Set<String> notProven = new LinkedHashSet<>();
        for (String name : required) {
            boolean passed = false;
            boolean failed = false;
            for (CheckResult r : results) {
                if (r != null && name != null && name.equals(r.name())) {
                    passed |= r.status() == Status.PASSED;
                    failed |= r.status() == Status.FAILED;
                }
            }
            if (name == null || (!passed && !failed)) {
                notProven.add(name);
            }
        }
        if (!notProven.isEmpty()) {
            throw new Stop(Stage.CHECKS,
                    "недостаточно доказательств: проверка пропущена или без результата: " + notProven);
        }
        return results.stream().filter(r -> r != null).toList();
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
        fixRounds++;
        out.println("[" + Stage.FIX + "] раунд " + fixRounds + " из " + MAX_FIX_ROUNDS
                + ", дефектов: " + defects.size());
        List<Defect> all = List.copyOf(defects);
        requireDone(Stage.FIX, call(Stage.FIX, "исполнитель", () -> in.executor().fix(dir, all)));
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
            case UNCONFIRMED -> throw new Stop(stage, "завершение внешнего вызова не подтверждено: " + msg);
        }
    }

    private interface Call<T> {
        T get() throws Exception;
    }

    private <T> T call(Stage stage, String what, Call<T> call) {
        try {
            return call.get();
        } catch (Unavailable e) {
            throw new Stop(stage, e.getMessage());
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
