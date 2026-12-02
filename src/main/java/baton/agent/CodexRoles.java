package baton.agent;

import baton.pipeline.Integrations.Architect;
import baton.pipeline.Integrations.Cancelled;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.ReviewContext;
import baton.pipeline.Integrations.Reviewer;
import baton.pipeline.Integrations.UnconfirmedTermination;
import baton.proc.CallLog;
import baton.proc.CancelToken;
import baton.proc.ProcessRunner;
import baton.tree.TreeCopy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Codex CLI: архитектор и независимый ревьюер. Каждый вызов — новая неинтерактивная сессия в режиме чтения. */
public final class CodexRoles {

    private final CliConfig config;
    private final AgentProcess process;

    public CodexRoles(CliConfig config, ProcessRunner runner, CancelToken cancel) {
        this(config, runner, cancel, CallLog.none());
    }

    public CodexRoles(CliConfig config, ProcessRunner runner, CancelToken cancel, CallLog log) {
        this.config = config;
        this.process = new AgentProcess(runner, cancel, log);
    }

    public Architect architect() {
        return spec -> {
            Path scratch = Files.createTempDirectory(config.scratchBase(), "baton-architect-");
            try {
                String json = call(scratch, Prompts.architect(spec), Contracts.PLAN_SCHEMA, "PLAN", "архитектор",
                        "архитектор (Codex)", role(true));
                return parse(() -> Contracts.parsePlan(json), "архитектор");
            } finally {
                TreeCopy.deleteRecursively(scratch);
            }
        };
    }

    public Reviewer reviewer() {
        return new Reviewer() {
            @Override
            public Review review(Path dir) {
                throw new IllegalStateException("ревьюеру нужен контекст ревью");
            }

            @Override
            public Review review(Path dir, ReviewContext ctx) throws Exception {
                String json = call(dir, Prompts.review(ctx.spec(), ctx.plan(), ctx.checks()),
                        Contracts.REVIEW_SCHEMA, "REVIEW", "ревьюер", "ревьюер (Codex)", role(false));
                return parse(() -> Contracts.parseReview(json), "ревьюер");
            }
        };
    }

    private interface Parser<T> {
        T get() throws JsonException, AgentUnable;
    }

    private <T> T parse(Parser<T> parser, String role) throws AgentFailure, AgentUnable {
        try {
            return parser.get();
        } catch (JsonException e) {
            process.failLast("некорректный ответ при коде 0: " + e.getMessage());
            throw new AgentFailure(role + ": некорректный ответ — " + e.getMessage());
        }
    }

    /** Итоговый JSON читается из отдельного файла текущего вызова (--output-last-message). */
    private RoleSettings role(boolean architect) throws AgentFailure {
        if (config.settings() == null) {
            throw new AgentFailure("настройки ролей не заданы или некорректны: " + config.settingsProblems());
        }
        return architect ? config.settings().architect() : config.settings().reviewer();
    }

    private String call(Path cwd, String prompt, String schema, String stage, String roleName, String what,
                        RoleSettings role)
            throws IOException, UnconfirmedTermination, Cancelled, AgentFailure {
        Path scratch = Files.createTempDirectory(config.scratchBase(), "baton-codex-");
        try {
            Path schemaFile = scratch.resolve("schema.json");
            Path outFile = scratch.resolve("last-message.json");
            Files.writeString(schemaFile, schema, StandardCharsets.UTF_8);
            List<String> args = new ArrayList<>(List.of("exec", "--sandbox", "read-only", "--skip-git-repo-check",
                    "--ephemeral", "--color", "never", "-C", cwd.toString()));
            args.addAll(List.of("-m", role.model(), "-c", "model_reasoning_effort=" + role.reasoning()));
            args.addAll(List.of("--output-schema", schemaFile.toString(), "-o", outFile.toString(), "-"));
            process.run(stage, roleName, config.codex(), args, cwd, prompt, config.timeout(), what);
            if (!Files.isRegularFile(outFile) || Files.size(outFile) == 0) {
                process.failLast("итоговый ответ не записан при коде 0");
                throw new AgentFailure(what + ": итоговый ответ не записан в файл вызова");
            }
            return readFinal(process, outFile, what);
        } finally {
            TreeCopy.deleteRecursively(scratch);
        }
    }

    /** Чтение итогового файла: любой сбой чтения при коде 0 помечает вызов сбойным, потоки сохраняются. */
    static String readFinal(AgentProcess process, Path outFile, String what) throws AgentFailure {
        try {
            return Files.readString(outFile, StandardCharsets.UTF_8).strip();
        } catch (java.nio.charset.CharacterCodingException e) {
            process.failLast("итоговый файл нечитаем как UTF-8 при коде 0");
            throw new AgentFailure(what + ": итоговый файл ответа нечитаем как UTF-8");
        } catch (IOException e) {
            process.failLast("итоговый файл не прочитан при коде 0: " + e);
            throw new AgentFailure(what + ": итоговый файл ответа не прочитан — " + e.getMessage());
        }
    }
}
