package baton.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Настройки ролей, заданные владельцем до запуска: модель и уровень рассуждений для архитектора и ревьюера
 * (Codex) и исполнителя (Claude Code). Читаются один раз при старте и не меняются до конца прогона.
 *
 * <pre>
 * {
 *   "architect": {"model": "gpt-6.2-sol", "reasoning": "high"},
 *   "executor":  {"model": "sonnet",      "reasoning": "high"},
 *   "reviewer":  {"model": "gpt-6.2-sol", "reasoning": "high"}
 * }
 * </pre>
 */
public record Settings(RoleSettings architect, RoleSettings executor, RoleSettings reviewer) {

    /** Допустимые уровни рассуждений Codex (архитектор и ревьюер). */
    static final Set<String> CODEX_LEVELS = Set.of("minimal", "low", "medium", "high", "xhigh");

    /** Допустимые уровни рассуждений Claude Code (исполнитель). */
    static final Set<String> CLAUDE_LEVELS = Set.of("low", "medium", "high", "xhigh", "max");

    /** Результат чтения: либо настройки, либо перечень всех найденных проблем. */
    public record Loaded(Settings settings, List<String> problems) {
    }

    private static final Map<String, String> ROLES = new LinkedHashMap<>();

    static {
        ROLES.put("architect", "архитектор");
        ROLES.put("executor", "исполнитель");
        ROLES.put("reviewer", "ревьюер");
    }

    public static Loaded load(Path file) {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (java.nio.file.NoSuchFileException e) {
            return fail("файл настроек не найден: " + file + ". Создайте его: по роли architect, executor и reviewer"
                    + " задайте model и reasoning (пример: docs/baton-settings.example.json)");
        } catch (IOException | RuntimeException e) {
            return fail("файл настроек нечитаем: " + file + " (" + e.getMessage() + ")");
        }
        Map<String, Object> root;
        try {
            root = Json.object(Json.parse(text));
        } catch (JsonException e) {
            return fail("файл настроек " + file + " не является корректным JSON-объектом: " + e.getMessage());
        }
        List<String> problems = new ArrayList<>();
        for (String key : root.keySet()) {
            if (!ROLES.containsKey(key)) {
                problems.add("неизвестная роль «" + key + "» в файле настроек (допустимы architect, executor, reviewer)");
            }
        }
        Map<String, RoleSettings> parsed = new LinkedHashMap<>();
        for (Map.Entry<String, String> role : ROLES.entrySet()) {
            RoleSettings r = role(root.get(role.getKey()), role.getKey(), role.getValue(), problems);
            parsed.put(role.getKey(), r);
        }
        if (!problems.isEmpty()) {
            return new Loaded(null, List.copyOf(problems));
        }
        return new Loaded(new Settings(parsed.get("architect"), parsed.get("executor"), parsed.get("reviewer")),
                List.of());
    }

    private static RoleSettings role(Object value, String key, String title, List<String> problems) {
        if (value == null) {
            problems.add("не заданы настройки роли «" + title + "» (" + key + "): нужны model и reasoning");
            return null;
        }
        if (!(value instanceof Map<?, ?> m)) {
            problems.add("настройки роли «" + title + "» (" + key + ") должны быть объектом с model и reasoning");
            return null;
        }
        boolean ok = true;
        for (Object k : m.keySet()) {
            if (!"model".equals(k) && !"reasoning".equals(k)) {
                problems.add("в настройках роли «" + title + "» лишнее поле «" + k + "»");
                ok = false;
            }
        }
        String model = text(m.get("model"));
        String reasoning = text(m.get("reasoning"));
        if (model == null) {
            problems.add("у роли «" + title + "» не задана model (непустая строка)");
            ok = false;
        }
        Set<String> levels = key.equals("executor") ? CLAUDE_LEVELS : CODEX_LEVELS;
        if (reasoning == null) {
            problems.add("у роли «" + title + "» не задан reasoning (допустимы " + sorted(levels) + ")");
            ok = false;
        } else if (!levels.contains(reasoning)) {
            problems.add("у роли «" + title + "» недопустимый reasoning «" + reasoning + "» (допустимы "
                    + sorted(levels) + ")");
            ok = false;
        }
        return ok ? new RoleSettings(model, reasoning) : null;
    }

    private static String text(Object v) {
        return v instanceof String s && !s.isBlank() ? s.strip() : null;
    }

    private static List<String> sorted(Set<String> levels) {
        return levels.stream().sorted().toList();
    }

    private static Loaded fail(String problem) {
        // отсутствие файла или битый JSON равносильны отсутствию всех шести значений
        List<String> problems = new ArrayList<>();
        problems.add(problem);
        return new Loaded(null, problems.stream().toList());
    }

    /** Строки для вывода при старте: все шесть значений. */
    public List<String> describe() {
        return List.of(
                "Настройки ролей — архитектор (Codex): модель " + architect.model() + ", рассуждение "
                        + architect.reasoning(),
                "Настройки ролей — исполнитель (Claude Code): модель " + executor.model() + ", рассуждение "
                        + executor.reasoning(),
                "Настройки ролей — ревьюер (Codex): модель " + reviewer.model() + ", рассуждение "
                        + reviewer.reasoning());
    }
}
