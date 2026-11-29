package baton.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Настройки CLI, фиксируемые на прогон: команды запуска (путь и фиксированные аргументы), настройки ролей
 * (модель и уровень рассуждений), таймаут вызова. Файл настроек ролей читается один раз при создании;
 * {@code settings} равно {@code null}, если файл неполон или некорректен ({@code settingsProblems} — причины).
 */
public record CliConfig(List<String> codex, List<String> claude, Settings settings, List<String> settingsProblems,
                        Path settingsFile, Duration timeout, Path scratchBase) {

    public CliConfig {
        codex = List.copyOf(codex);
        claude = List.copyOf(claude);
        settingsProblems = List.copyOf(settingsProblems);
    }

    /** Конфигурация с готовыми настройками ролей (без файла). */
    public static CliConfig of(List<String> codex, List<String> claude, Settings settings, Duration timeout,
                               Path scratchBase) {
        return new CliConfig(codex, claude, settings, List.of(), null, timeout, scratchBase);
    }

    /**
     * Пути: BATON_CODEX, BATON_CLAUDE; файл настроек ролей: BATON_SETTINGS, иначе {@code ~/.baton/settings.json};
     * BATON_CALL_TIMEOUT_MINUTES.
     */
    public static CliConfig fromEnvironment(Map<String, String> env) {
        return fromEnvironment(env, Path.of(System.getProperty("user.home")));
    }

    public static CliConfig fromEnvironment(Map<String, String> env, Path home) {
        long minutes = 30;
        String t = env.get("BATON_CALL_TIMEOUT_MINUTES");
        if (t != null && !t.isBlank()) {
            try {
                minutes = Math.max(1, Long.parseLong(t.strip()));
            } catch (NumberFormatException ignored) {
                // остаётся значение по умолчанию
            }
        }
        String configured = env.get("BATON_SETTINGS");
        Path settingsFile;
        Settings.Loaded loaded;
        try {
            settingsFile = configured != null && !configured.isBlank()
                    ? Path.of(configured.strip())
                    : home.resolve(".baton").resolve("settings.json");
            loaded = Settings.load(settingsFile);
        } catch (java.nio.file.InvalidPathException e) {
            settingsFile = null;
            loaded = new Settings.Loaded(null, List.of("некорректный путь к файлу настроек в BATON_SETTINGS: "
                    + configured + " (" + e.getReason() + ")"));
        }
        return new CliConfig(
                List.of(executable(env.get("BATON_CODEX"), "codex", env)),
                List.of(executable(env.get("BATON_CLAUDE"), "claude", env)),
                loaded.settings(), loaded.problems(), settingsFile,
                Duration.ofMinutes(minutes),
                Path.of(System.getProperty("java.io.tmpdir")));
    }

    private static String executable(String configured, String name, Map<String, String> env) {
        if (configured != null && !configured.isBlank()) {
            return configured.strip();
        }
        String path = env.getOrDefault("PATH", env.getOrDefault("Path", ""));
        for (String dir : path.split(java.io.File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String ext : new String[] {".exe", ".cmd", ".bat", ""}) {
                try {
                    Path candidate = Path.of(dir.strip(), name + ext);
                    if (Files.isRegularFile(candidate)) {
                        return candidate.toString();
                    }
                } catch (RuntimeException ignored) {
                    // некорректный элемент PATH
                }
            }
        }
        return name;
    }
}
