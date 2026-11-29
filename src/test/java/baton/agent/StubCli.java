package baton.agent;

import baton.proc.ChildCommand;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Сценарий подставных CLI codex и claude и чтение журнала их запусков. */
final class StubCli {

    final Path scenario;
    final Map<String, Object> data = new LinkedHashMap<>();
    final List<Object> calls = new ArrayList<>();

    StubCli(Path dir, Path lockFile) {
        this.scenario = dir.resolve("scenario.json");
        data.put("lockFile", lockFile.toString());
        data.put("codexVersion", "codex-cli 9.9.9");
        data.put("claudeVersion", "8.8.8 (Claude Code)");
        data.put("calls", calls);
    }

    StubCli call(Map<String, Object> behavior) {
        calls.add(behavior);
        return this;
    }

    void write() throws IOException {
        Files.writeString(scenario, Json.write(data), StandardCharsets.UTF_8);
    }

    private static String classpath() {
        try {
            String test = Path.of(StubAgent.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toString();
            String main = Path.of(Json.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
            return test + File.pathSeparator + main;
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> prefix(String kind) {
        return List.of(ChildCommand.java(), "-cp", classpath(), StubAgent.class.getName(), scenario.toString(), kind);
    }

    CliConfig config(Duration timeout, Path scratch) throws IOException {
        write();
        return CliConfig.of(prefix("codex"), prefix("claude"), settings(), timeout, scratch);
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> invocations() throws Exception {
        List<Map<String, Object>> all = new ArrayList<>();
        for (int i = 0; Files.exists(Path.of(scenario + ".inv" + i + ".json")); i++) {
            all.add(Json.object(Json.parse(Files.readString(Path.of(scenario + ".inv" + i + ".json")))));
        }
        return all;
    }

    int agentCallsSafe() {
        try {
            return agentCalls().size();
        } catch (Exception e) {
            return 0;
        }
    }

    /** Только вызовы агентов (без проверок версий и входа). */
    List<Map<String, Object>> agentCalls() throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> inv : invocations()) {
            List<Object> args = Json.array(inv.get("args"));
            if (!args.equals(List.of("--version")) && !args.equals(List.of("login", "status"))
                    && !args.equals(List.of("auth", "status"))) {
                out.add(inv);
            }
        }
        return out;
    }

    /** Разные настройки у архитектора, исполнителя и ревьюера. */
    static Settings settings() {
        return new Settings(new RoleSettings("gpt-arch", "high"), new RoleSettings("claude-exec", "medium"),
                new RoleSettings("gpt-rev", "xhigh"));
    }

    // ---------- готовые поведения ----------

    static Map<String, Object> ok(Object payload) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", "ok");
        m.put("payload", payload);
        return m;
    }

    static Map<String, Object> with(Map<String, Object> behavior, String key, Object value) {
        behavior.put(key, value);
        return behavior;
    }

    static Map<String, Object> mode(String mode) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", mode);
        return m;
    }

    static Map<String, Object> plan(String id, String... checkArgs) {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("id", id);
        check.put("executable", ChildCommand.java());
        check.put("args", checkArgs.length == 0 ? ChildCommand.args("exit", "0") : ChildCommand.args(checkArgs));
        check.put("timeoutSeconds", 60L);
        return planWith(List.of(check));
    }

    static Map<String, Object> planWith(List<Map<String, Object>> checks) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("status", "ready");
        p.put("message", "");
        p.put("text", "План: создать приложение и README");
        p.put("externalReviewRecommended", false);
        p.put("checks", checks);
        return p;
    }

    static Map<String, Object> executorDone() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("status", "done");
        p.put("message", "готово");
        return p;
    }

    static Map<String, Object> implementCall() {
        Map<String, Object> writes = new LinkedHashMap<>();
        writes.put("README.md", "# Приложение\n\nЗапуск: java App\n");
        writes.put("src/App.java", "class App {}");
        return with(ok(executorDone()), "writes", writes);
    }

    static Map<String, Object> reviewApproved() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("verdict", "APPROVED");
        p.put("conclusion", "Принять");
        p.put("findings", List.of(Map.of("text", "мелочь", "blocking", false)));
        return p;
    }

    static Map<String, Object> review(String verdict, String conclusion, boolean blocking, String finding) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("verdict", verdict);
        p.put("conclusion", conclusion);
        p.put("findings", finding == null ? List.of() : List.of(Map.of("text", finding, "blocking", blocking)));
        return p;
    }
}
