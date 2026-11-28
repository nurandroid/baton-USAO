package baton.pipeline;

import baton.pipeline.Integrations.Artifact;
import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.CheckResult;
import baton.pipeline.Integrations.Cycle;
import baton.pipeline.Integrations.Evidence;
import baton.pipeline.Integrations.Finding;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.StoppedEvidence;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Сохраняет доказательства в отдельной папке запуска рядом с прототипом:
 * {@code <папка>.baton/run-<время>}. Каждый запуск получает новую папку, прежние попытки не затрагиваются.
 */
public final class DiskEvidenceStore implements Integrations.EvidenceStore, CheckJournal {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    private final Clock clock;
    private Path runFolder;
    private boolean journaled;
    private int journaledCycle;

    public DiskEvidenceStore(Clock clock) {
        this.clock = clock;
    }

    /** Папка доказательств текущего запуска (создаётся при первом обращении). */
    public synchronized Path runFolder(Path prototype) throws IOException {
        if (runFolder == null) {
            Path abs = prototype.toAbsolutePath().normalize();
            Path base = abs.resolveSibling(abs.getFileName() + ".baton");
            Files.createDirectories(base);
            String stamp = "run-" + STAMP.format(clock.instant());
            for (int i = 0; ; i++) {
                Path candidate = base.resolve(i == 0 ? stamp : stamp + "-" + i);
                try {
                    Files.createDirectory(candidate);
                    runFolder = candidate;
                    break;
                } catch (FileAlreadyExistsException e) {
                    // папка занята другой попыткой — берём следующую
                }
            }
        }
        return runFolder;
    }

    /** Дописывает результат команды в checks.txt; ранее записанное не затрагивается. */
    @Override
    public synchronized void append(Path prototype, int cycle, CheckResult result) throws IOException {
        Path file = runFolder(prototype).resolve("checks.txt");
        StringBuilder sb = new StringBuilder();
        if (cycle != journaledCycle) {
            sb.append(cycleHeader(cycle));
        }
        sb.append(resultText(result));
        Files.writeString(file, sb, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        journaled = true;
        journaledCycle = cycle;
    }

    @Override
    public Set<Artifact> save(Path dir, Evidence evidence) throws IOException {
        Path folder = runFolder(dir);
        write(folder.resolve("plan.txt"), planText(evidence.plan()));
        if (!journaled) {
            write(folder.resolve("checks.txt"), checksText(evidence.cycles()));
        }
        write(folder.resolve("fingerprint.txt"), String.valueOf(evidence.fingerprint()) + "\n");
        write(folder.resolve("review.txt"), reviewText(evidence.review()));
        write(folder.resolve("report.txt"), String.join("\n", evidence.report()) + "\n");

        Set<Artifact> saved = EnumSet.noneOf(Artifact.class);
        if (nonEmpty(folder.resolve("plan.txt")) && nonEmpty(folder.resolve("fingerprint.txt"))
                && nonEmpty(folder.resolve("report.txt")) && checksJournalComplete(folder, evidence.cycles())) {
            saved.add(Artifact.CHECK_RESULTS);
        }
        if (nonEmpty(folder.resolve("review.txt"))) {
            saved.add(Artifact.REVIEW_CONCLUSION);
        }
        if (hasRunInstructions(dir)) {
            saved.add(Artifact.RUN_INSTRUCTIONS);
        }
        return saved;
    }

    @Override
    public void saveStopped(Path dir, StoppedEvidence stopped) throws IOException {
        Path folder = runFolder(dir);
        if (stopped.plan() != null) {
            write(folder.resolve("plan.txt"), planText(stopped.plan()));
        }
        if (!journaled && stopped.cycles() != null && !stopped.cycles().isEmpty()) {
            write(folder.resolve("checks.txt"), checksText(stopped.cycles()));
        }
        if (stopped.fingerprint() != null) {
            write(folder.resolve("fingerprint.txt"), stopped.fingerprint() + "\n");
        }
        if (stopped.review() != null) {
            write(folder.resolve("review.txt"), reviewText(stopped.review()));
        }
        write(folder.resolve("report.txt"), "ОСТАНОВКА на этапе " + stopped.stage() + ": " + stopped.reason()
                + "\nВыполнено:\n" + String.join("\n", stopped.work()) + "\n");
        write(folder.resolve("stopped.txt"), stopped.stage() + "\n" + stopped.reason() + "\n");
    }

    /** Читаемая непустая инструкция запуска в корне прототипа: README* или RUN*. */
    static boolean hasRunInstructions(Path prototype) {
        try (Stream<Path> files = Files.list(prototype)) {
            return files.anyMatch(f -> {
                String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
                return Files.isRegularFile(f) && (name.startsWith("readme") || name.startsWith("run"))
                        && readableNonBlank(f);
            });
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Файл читается как UTF-8 и содержит хотя бы одну непустую строку, не являющуюся заголовком
     * (строка, начинающаяся с «#»). Полноту и понятность инструкции оценивает ревьюер.
     */
    private static boolean readableNonBlank(Path file) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(Files.readAllBytes(file))).toString();
            return text.lines().map(String::strip).anyMatch(line -> !line.isEmpty() && !line.startsWith("#"));
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean nonEmpty(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static void write(Path file, String text) throws IOException {
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static String planText(Plan plan) {
        StringBuilder sb = new StringBuilder(plan == null ? "план отсутствует" : plan.text()).append("\n");
        if (plan != null && plan.checks() != null) {
            sb.append("\nОбязательные проверки:\n");
            for (CheckCommand c : plan.checks()) {
                sb.append("- ").append(c.id()).append(": ").append(c.commandLine())
                        .append(" [таймаут ").append(c.timeout().toSeconds()).append(" с]\n");
            }
        }
        return sb.toString();
    }

    /** Журнал на диске должен точно совпадать с фактическими результатами всех циклов: ни потерь, ни подмен. */
    private static boolean checksJournalComplete(Path folder, List<Cycle> cycles) {
        try {
            return !cycles.isEmpty()
                    && Files.readString(folder.resolve("checks.txt"), StandardCharsets.UTF_8)
                            .equals(checksText(cycles));
        } catch (IOException e) {
            return false;
        }
    }

    private static String cycleHeader(int cycle) {
        return "# Цикл " + cycle + "\n";
    }

    private static String resultText(CheckResult r) {
        StringBuilder sb = new StringBuilder();
        sb.append("== ").append(r.name()).append(" — ").append(r.status()).append('\n');
        if (r.command() != null) {
            sb.append("команда: ").append(r.command()).append('\n');
        }
        if (r.exitCode() != null) {
            sb.append("код выхода: ").append(r.exitCode()).append('\n');
        }
        sb.append("детали: ").append(r.details()).append('\n');
        sb.append("--- stdout ---\n").append(r.stdout()).append("\n--- stderr ---\n")
                .append(r.stderr()).append('\n');
        return sb.toString();
    }

    private static String checksText(List<Cycle> cycles) {
        if (cycles == null || cycles.isEmpty()) {
            return "проверки не выполнялись\n";
        }
        StringBuilder sb = new StringBuilder();
        for (Cycle cycle : cycles) {
            sb.append(cycleHeader(cycle.number()));
            for (CheckResult r : cycle.results()) {
                sb.append(resultText(r));
            }
        }
        return sb.toString();
    }

    private static String reviewText(Review review) {
        if (review == null) {
            return "ревью не получено\n";
        }
        StringBuilder sb = new StringBuilder("Вердикт: ").append(review.verdict()).append('\n')
                .append(review.conclusion()).append('\n');
        if (review.findings() != null) {
            for (Finding f : review.findings()) {
                sb.append(f.blocking() ? "[блокирующее] " : "[неблокирующее] ").append(f.text()).append('\n');
            }
        }
        return sb.toString();
    }
}
