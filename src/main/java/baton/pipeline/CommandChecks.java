package baton.pipeline;

import baton.pipeline.Integrations.Cancelled;
import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.CheckResult;
import baton.pipeline.Integrations.Status;
import baton.proc.CancelToken;
import baton.proc.ProcessRequest;
import baton.proc.ProcessResult;
import baton.proc.ProcessRunner;
import baton.tree.TreeCopy;
import baton.tree.TreeException;
import baton.tree.TreeSnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Выполняет команды проверок из утверждённого плана в одной свежей временной копии на цикл.
 * Успех команды — только код 0. Исходные элементы копии после каждой команды сверяются с оригиналом.
 */
public final class CommandChecks implements Integrations.Checks {

    private static final System.Logger LOG = System.getLogger(CommandChecks.class.getName());
    private static final int TAIL = 4000;

    private final ProcessRunner runner;
    private final Path tempBase;
    private final CancelToken cancel;
    private final CheckJournal journal;
    private int cycle;

    public CommandChecks(ProcessRunner runner, Path tempBase, CancelToken cancel, CheckJournal journal) {
        this.runner = runner;
        this.tempBase = tempBase;
        this.cancel = cancel;
        this.journal = journal;
    }

    @Override
    public List<CheckResult> run(Path dir, List<CheckCommand> commands)
            throws IOException, TreeException, Cancelled {
        int cycleNumber = ++cycle;
        TreeSnapshot original = TreeSnapshot.of(dir);
        Path copy = Files.createTempDirectory(tempBase, "baton-copy-");
        boolean keep = false;
        try {
            TreeCopy.copy(dir, copy);
            if (!TreeSnapshot.of(copy).fingerprint().equals(original.fingerprint())) {
                throw new TreeException("копия не совпала с оригиналом", copy);
            }
            List<CheckResult> results = new ArrayList<>();
            boolean technicalStop = false;
            for (CheckCommand command : commands) {
                if (technicalStop) {
                    CheckResult skipped = new CheckResult(command.id(), Status.SKIPPED,
                            "не выполнена из-за предыдущей технической остановки", command.commandLine(),
                            null, "", "");
                    results.add(skipped);
                    try {
                        journal.append(dir, cycleNumber, skipped);
                    } catch (IOException | RuntimeException e) {
                        if (!keep) {
                            throw e;
                        }
                        // неподтверждённая остановка важнее сбоя записи: замок должен остаться
                    }
                    continue;
                }
                if (cancel.isCancelled()) {
                    throw new Cancelled(); // после запроса отмены новые команды не запускаются
                }
                CheckResult result = execute(command, copy, original);
                if (result.status() == Status.UNCONFIRMED) {
                    keep = true; // фиксируется до записи журнала
                }
                try {
                    journal.append(dir, cycleNumber, result);
                } catch (IOException | RuntimeException e) {
                    if (result.status() != Status.UNCONFIRMED) {
                        throw e;
                    }
                    // неподтверждённая остановка важнее сбоя записи: замок должен остаться
                    result = new CheckResult(result.name(), result.status(),
                            result.details() + " (журнал недоступен: " + e.getMessage() + ")", result.command(),
                            result.exitCode(), result.stdout(), result.stderr());
                }
                results.add(result);
                if (result.status() == Status.ERROR || result.status() == Status.UNCONFIRMED) {
                    technicalStop = true;
                }
            }
            return results;
        } finally {
            if (!keep && !TreeCopy.deleteRecursively(copy)) {
                LOG.log(System.Logger.Level.WARNING, "Не удалось очистить временную копию: {0}", copy);
            }
        }
    }

    private CheckResult execute(CheckCommand command, Path copy, TreeSnapshot original) {
        String line = command.commandLine();
        String executable = command.executable();
        if (isProjectFile(executable)) {
            Path target = projectFile(executable, copy);
            if (target == null) {
                return new CheckResult(command.id(), Status.ERROR,
                        "файл проекта не найден в копии прототипа: " + executable
                                + "; одноимённая команда из PATH не запускается", line, null, "", "");
            }
            executable = target.toString();
        }
        ProcessResult r = runner.run(new ProcessRequest(executable, command.args(), copy, null, command.timeout()),
                cancel);
        if (!r.terminationConfirmed()) {
            return result(command, Status.UNCONFIRMED, r.detail(), line, null, r);
        }
        switch (r.outcome()) {
            case START_FAILED:
                return result(command, Status.ERROR, r.detail(), line, null, r);
            case TIMED_OUT:
                return result(command, Status.ERROR, "таймаут " + command.timeout().toSeconds() + " с", line, null, r);
            case CANCELLED:
                return result(command, Status.ERROR, "отмена", line, null, r);
            case ERROR:
                return result(command, Status.ERROR, r.detail(), line, null, r);
            default:
                break;
        }
        if (cancel.isCancelled() && r.exitCode() != 0) {
            // Ctrl+C дошёл и до самой команды: ненулевой код — следствие отмены, а не дефект проверки
            return result(command, Status.ERROR, "отмена владельцем (Ctrl+C): команда прервана, код "
                    + r.exitCode(), line, r.exitCode(), r);
        }
        Optional<String> violation = original.firstViolationIn(copy);
        if (violation.isPresent()) {
            return result(command, Status.ERROR, "команда повредила исходные элементы копии: "
                    + violation.get(), line, r.exitCode(), r);
        }
        if (r.exitCode() == 0) {
            return result(command, Status.PASSED, "код 0", line, 0, r);
        }
        return result(command, Status.FAILED, "код " + r.exitCode() + "; вывод: " + tail(r), line, r.exitCode(), r);
    }

    private static CheckResult result(CheckCommand c, Status status, String details, String line, Integer code,
                                      ProcessResult r) {
        return new CheckResult(c.id(), status, details, line, code, r.stdout(), r.stderr());
    }

    private static String tail(ProcessResult r) {
        String all = (r.stdout() + "\n" + r.stderr()).strip();
        return all.length() <= TAIL ? all : "…" + all.substring(all.length() - TAIL);
    }

    /** Относительный путь с разделителем или файл в корне копии разрешается относительно копии. */
    /**
     * Файл проекта, который создаёт исполнитель и который запускается из копии прототипа: имена {@code mvnw*},
     * {@code gradlew*} и любые пути с разделителем. Прочие имена — инструменты хоста.
     */
    public static boolean isProjectFile(String executable) {
        String name = executable.toLowerCase(java.util.Locale.ROOT);
        return executable.contains("/") || executable.contains("\\")
                || name.startsWith("mvnw") || name.startsWith("gradlew");
    }

    /**
     * Абсолютный путь к запускаемому файлу: обычный файл либо ярлык приложения Windows (app execution alias, например
     * {@code WindowsApps\python.exe}), который {@code isRegularFile} не считает файлом, но ОС запускает.
     */
    public static boolean isLaunchableFile(Path p) {
        try {
            return Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Файл проекта в копии прототипа (или абсолютный путь); {@code null}, если файла нет. */
    private static Path projectFile(String executable, Path copy) {
        try {
            Path p = Path.of(executable);
            if (p.isAbsolute()) {
                return isLaunchableFile(p) ? p : null;
            }
            Path target = copy.resolve(executable);
            return Files.isRegularFile(target) ? target : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
