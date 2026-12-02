package baton.agent;

import baton.pipeline.Integrations.Preflight;
import baton.pipeline.Integrations.PreflightResult;
import baton.proc.CallLog;
import baton.proc.CancelToken;
import baton.proc.ProcessRunner;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Проверка CLI под замком до архитектора: нет API-ключей, версии определяются, вход выполнен через подписки.
 * Значения ключей нигде не выводятся.
 */
public final class CliPreflight implements Preflight {

    /** Переменные окружения, переключающие CLI на платный API. */
    static final List<String> API_KEYS = List.of(
            "OPENAI_API_KEY", "CODEX_API_KEY", "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN");

    private final CliConfig config;
    private final AgentProcess process;
    private final Map<String, String> env;
    private final Path scratch;

    public CliPreflight(CliConfig config, ProcessRunner runner, CancelToken cancel, Map<String, String> env) {
        this(config, runner, cancel, env, CallLog.none());
    }

    public CliPreflight(CliConfig config, ProcessRunner runner, CancelToken cancel, Map<String, String> env,
                        CallLog log) {
        this.config = config;
        this.process = new AgentProcess(runner, cancel, log);
        this.env = env;
        this.scratch = config.scratchBase();
    }

    /** Настройки ролей показываются при старте, до первого процесса (в том числе проверки версий). */
    @Override
    public List<String> startupFacts() {
        return config.settings() == null ? List.of() : config.settings().describe();
    }

    @Override
    public PreflightResult check() throws Exception {
        List<String> problems = new ArrayList<>();
        List<String> facts = new ArrayList<>();
        problems.addAll(config.settingsProblems());
        for (String key : API_KEYS) {
            String v = env.get(key);
            if (v != null && !v.isBlank()) {
                problems.add("в окружении задан API-ключ " + key
                        + " (значение не показывается); работа допустима только по подпискам");
            }
        }
        if (!problems.isEmpty()) {
            return new PreflightResult(problems, facts);
        }

        String codexVersion = version("Codex CLI", config.codex(), problems);
        String claudeVersion = version("Claude Code", config.claude(), problems);
        if (codexVersion != null) {
            facts.add("Codex CLI: " + codexVersion);
            String status = status("Codex CLI", config.codex(), List.of("login", "status"), problems);
            if (status != null && !status.toLowerCase().contains("chatgpt")) {
                process.failLast("вход через подписку ChatGPT не подтверждён");
                problems.add("Codex CLI не выполнил вход через подписку ChatGPT");
            }
        }
        if (claudeVersion != null) {
            facts.add("Claude Code: " + claudeVersion);
            String status = status("Claude Code", config.claude(), List.of("auth", "status"), problems);
            if (status != null) {
                int before = problems.size();
                checkClaudeAuth(status, problems);
                if (problems.size() > before) {
                    process.failLast(problems.get(problems.size() - 1));
                }
            }
        }
        return new PreflightResult(problems, facts);
    }

    private String version(String name, List<String> cmd, List<String> problems) throws Exception {
        try {
            String out = process.run("CLI", "версия " + name, cmd, List.of("--version"), scratch, null,
                    config.timeout(), name + " --version").stdout().strip();
            if (out.isEmpty()) {
                process.failLast("версия не определена (пустой вывод)");
                problems.add(name + ": версия не определена");
                return null;
            }
            return out.lines().findFirst().orElse(out);
        } catch (AgentFailure e) {
            problems.add(name + " недоступен: " + e.getMessage());
            return null;
        }
    }

    private String status(String name, List<String> cmd, List<String> args, List<String> problems) throws Exception {
        try {
            var r = process.run("CLI", "вход " + name, cmd, args, scratch, null, config.timeout(),
                    name + " " + String.join(" ", args));
            return r.stdout() + "\n" + r.stderr();
        } catch (AgentFailure e) {
            problems.add(name + ": вход не подтверждён — " + e.getMessage());
            return null;
        }
    }

    private static void checkClaudeAuth(String status, List<String> problems) {
        try {
            Map<String, Object> o = Json.object(Json.parse(status.strip()));
            if (!Boolean.TRUE.equals(o.get("loggedIn"))) {
                problems.add("Claude Code: вход не выполнен");
            } else if (!"claude.ai".equals(o.get("authMethod"))) {
                problems.add("Claude Code: вход не через подписку claude.ai (способ: " + o.get("authMethod") + ")");
            }
        } catch (JsonException e) {
            problems.add("Claude Code: статус входа не разобран — " + e.getMessage());
        }
    }
}
