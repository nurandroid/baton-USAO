package baton.agent;

import baton.pipeline.Integrations.AgentOutcome;
import baton.pipeline.Integrations.Defect;
import baton.pipeline.Integrations.Executor;
import baton.pipeline.Integrations.Plan;
import baton.proc.CallLog;
import baton.proc.CancelToken;
import baton.proc.ProcessResult;
import baton.proc.ProcessRunner;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Claude Code: реализует и исправляет прототип в его рабочей папке. Каждый вызов — новая неинтерактивная
 * сессия без сохранения; задание передаётся через stdin. Сборка разрешена, операции Git запрещены.
 */
public final class ClaudeExecutor implements Executor {

    /** Разрешённые инструменты: правка файлов и сборка. */
    static final List<String> ALLOWED = List.of("Bash", "PowerShell", "Edit", "Write", "Read", "Glob", "Grep");

    /**
     * Запрещённые операции: любой вызов git, в том числе с параметрами до подкоманды. Режим bypassPermissions
     * снимает отказ записи в скрытые папки (.mvn), но эти запреты в нём остаются в силе.
     */
    static final List<String> DISALLOWED = List.of(
            "Bash(git:*)", "Bash(git *)", "PowerShell(git:*)", "PowerShell(git *)",
            // запись инструментами в любую папку .git (корневую, вложенную, по абсолютному пути соседнего репозитория)
            "Edit(**/.git/**)", "Write(**/.git/**)", "Edit(//**/.git/**)", "Write(//**/.git/**)");

    private final CliConfig config;
    private final AgentProcess process;
    private String spec;
    private Plan plan;

    public ClaudeExecutor(CliConfig config, ProcessRunner runner, CancelToken cancel) {
        this(config, runner, cancel, CallLog.none());
    }

    public ClaudeExecutor(CliConfig config, ProcessRunner runner, CancelToken cancel, CallLog log) {
        this.config = config;
        this.process = new AgentProcess(runner, cancel, log);
    }

    @Override
    public AgentOutcome implement(Path dir, String spec, Plan plan) throws Exception {
        this.spec = spec;
        this.plan = plan;
        return call(dir, Prompts.implement(spec, plan), "EXECUTE", "исполнитель", "исполнитель (Claude Code)");
    }

    @Override
    public AgentOutcome fix(Path dir, List<Defect> defects) throws Exception {
        return call(dir, Prompts.fix(spec, plan, defects), "FIX", "исполнитель-исправление",
                "исполнитель (Claude Code), исправление");
    }

    /** Итоговые аргументы Claude Code одного вызова: модель всегда передаётся явно. */
    static List<String> arguments(CliConfig config) throws AgentFailure {
        if (config.settings() == null) {
            throw new AgentFailure("настройки ролей не заданы или некорректны: " + config.settingsProblems());
        }
        RoleSettings role = config.settings().executor();
        List<String> args = new ArrayList<>(List.of("-p", "--output-format", "json",
                "--json-schema", Contracts.EXECUTOR_SCHEMA, "--no-session-persistence",
                "--permission-mode", "bypassPermissions"));
        args.addAll(List.of("--model", role.model(), "--effort", role.reasoning()));
        args.add("--allowedTools");
        args.addAll(ALLOWED);
        args.add("--disallowedTools");
        args.addAll(DISALLOWED);
        return args;
    }

    private AgentOutcome call(Path dir, String prompt, String stage, String role, String what) throws Exception {
        List<String> args = arguments(config);
        ProcessResult r = process.run(stage, role, config.claude(), args, dir, prompt, config.timeout(), what);
        try {
            return Contracts.parseExecutor(Contracts.claudeStructuredOutput(r.stdout()));
        } catch (JsonException e) {
            if (SubscriptionLimit.matches(r.stdout())) {
                process.failLast("исчерпан подписочный лимит");
                throw new SubscriptionLimit(what, AgentProcess.tail(r.stdout()));
            }
            process.failLast("некорректный или усечённый ответ при коде 0: " + e.getMessage());
            throw new AgentFailure(what + ": некорректный или усечённый ответ — " + e.getMessage());
        }
    }
}
