package baton.agent;

import baton.pipeline.CommandChecks;
import baton.pipeline.Integrations.Cancelled;
import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.Environment;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.UnconfirmedTermination;
import baton.proc.CancelToken;
import baton.proc.ProcessRequest;
import baton.proc.ProcessResult;
import baton.proc.ProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Проверка инструментов хоста после получения плана и до утверждения. Файлы проекта, которые создаст
 * исполнитель (имена {@code mvnw*}, {@code gradlew*} и любые пути с разделителем), здесь не проверяются:
 * их отсутствие обнаруживается после реализации, перед соответствующей командой.
 * Для Python дополнительно проверяется, что найденный файл — рабочий интерпретатор, а не заглушка
 * Microsoft Store.
 */
public final class HostEnvironment implements Environment {

    private static final Pattern PYTHON_VERSION = Pattern.compile("(?m)^\\s*Python\\s+\\d+\\.\\d+");

    /** Поиск исполняемых файлов по имени; подменяется в испытаниях. */
    @FunctionalInterface
    public interface Locator {
        List<Path> find(String executable) throws Exception;
    }

    private final ProcessRunner runner;
    private final CancelToken cancel;
    private final Path scratch;
    private final Locator locator;
    /** Проверенные пути инструментов хоста: pin использует именно их. */
    private final java.util.Map<String, Path> verified = new java.util.HashMap<>();

    public HostEnvironment(ProcessRunner runner, CancelToken cancel, Path scratch) {
        this.runner = runner;
        this.cancel = cancel;
        this.scratch = scratch;
        this.locator = this::locateWithSystemTool;
    }

    public HostEnvironment(ProcessRunner runner, CancelToken cancel, Path scratch, Locator locator) {
        this.runner = runner;
        this.cancel = cancel;
        this.scratch = scratch;
        this.locator = locator;
    }

    /** Исполняемый файл создаёт исполнитель в прототипе, а не предоставляет хост. */
    public static boolean isProjectFile(String executable) {
        return CommandChecks.isProjectFile(executable);
    }

    static boolean isPython(String executable) {
        String name = executable.toLowerCase(Locale.ROOT).replaceAll("\\.(exe|cmd|bat)$", "");
        return name.equals("python") || name.equals("python3") || name.equals("py");
    }

    @Override
    public List<String> problems(Plan plan) throws Exception {
        List<String> problems = new ArrayList<>();
        for (CheckCommand c : plan.checks()) {
            String exe = c.executable();
            if (isProjectFile(exe)) {
                Path p = Path.of(exe);
                if (p.isAbsolute() && !CommandChecks.isLaunchableFile(p)) {
                    problems.add("не найден файл " + exe + " (команда " + c.id() + ")");
                }
                continue;
            }
            List<Path> found = locator.find(exe);
            if (found.isEmpty()) {
                problems.add("инструмент «" + exe + "» не найден на хосте (команда " + c.id() + ")");
            } else if (isPython(exe) && !workingPython(found.get(0))) {
                problems.add("Python («" + exe + "», команда " + c.id() + ") недоступен: первым в PATH разрешается "
                        + found.get(0) + " — заглушка Microsoft Store или неработающий файл, именно его запустит BATON; "
                        + "установите интерпретатор или уберите заглушку из PATH");
            } else {
                verified.put(exe, found.get(0).toAbsolutePath());
            }
        }
        return problems;
    }

    /**
     * Заменяет имена инструментов хоста абсолютными путями проверенных файлов. Файлы проекта
     * ({@code mvnw*}, пути с разделителем) остаются как есть и запускаются из копии прототипа.
     */
    @Override
    public Plan pin(Plan plan) throws Exception {
        List<CheckCommand> pinned = new ArrayList<>();
        for (CheckCommand c : plan.checks()) {
            if (isProjectFile(c.executable())) {
                pinned.add(c);
                continue;
            }
            Path path = verified.get(c.executable());
            if (path == null) {
                List<Path> found = locator.find(c.executable());
                if (found.isEmpty()) {
                    throw new IllegalStateException("инструмент «" + c.executable() + "» не найден на хосте");
                }
                path = found.get(0).toAbsolutePath();
            }
            pinned.add(new CheckCommand(c.id(), path.toString(), c.args(), c.timeout()));
        }
        return new Plan(plan.text(), plan.externalReviewRecommended(), pinned);
    }

    /**
     * Проверяется тот файл, который ОС разрешит первым (его и запустит BATON). Рабочий интерпретатор отвечает
     * на {@code --version} строкой «Python N.M…» с кодом 0.
     */
    private boolean workingPython(Path candidate) throws UnconfirmedTermination, Cancelled {
        ProcessResult r = runner.run(new ProcessRequest(candidate.toString(), List.of("--version"), scratch, null,
                Duration.ofSeconds(30)), cancel);
        if (!r.terminationConfirmed()) {
            throw new UnconfirmedTermination("проверка " + candidate + ": " + r.detail());
        }
        if (r.outcome() == ProcessResult.Outcome.CANCELLED) {
            throw new Cancelled();
        }
        return r.outcome() == ProcessResult.Outcome.EXITED && r.exitCode() == 0
                && PYTHON_VERSION.matcher(r.stdout() + "\n" + r.stderr()).find();
    }

    private List<Path> locateWithSystemTool(String exe) throws UnconfirmedTermination, Cancelled {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        ProcessResult r = runner.run(new ProcessRequest(windows ? "where" : "which", List.of(exe), scratch, null,
                Duration.ofSeconds(30)), cancel);
        if (!r.terminationConfirmed()) {
            throw new UnconfirmedTermination("проверка " + exe + ": " + r.detail());
        }
        if (r.outcome() == ProcessResult.Outcome.CANCELLED) {
            throw new Cancelled();
        }
        List<Path> found = new ArrayList<>();
        if (r.outcome() == ProcessResult.Outcome.EXITED && r.exitCode() == 0) {
            r.stdout().lines().map(String::strip).filter(l -> !l.isEmpty()).forEach(l -> found.add(Path.of(l)));
        }
        return found;
    }
}
