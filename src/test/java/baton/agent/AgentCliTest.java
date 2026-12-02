package baton.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import baton.pipeline.BatonCli;
import baton.pipeline.CommandChecks;
import baton.pipeline.DiskEvidenceStore;
import baton.pipeline.Integrations;
import baton.pipeline.TreeFingerprint;
import baton.proc.CancelToken;
import baton.proc.ProcessRunner;
import baton.tree.TreeCopy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Реальные адаптеры ролей и проверки CLI поверх подставных codex и claude. */
class AgentCliTest {

    static final String SPEC = "ТЗ: напиши утилиту «Привет, мир» — проверь UTF-8 ✓";

    /** Вне @TempDir: оставшиеся процессы могут ещё держать папки, удаление — по возможности. */
    Path tmp;

    Path spec;
    Path proto;
    Path lock;
    Path stubDir;
    Path scratch;
    Path tempBase;
    StubCli stub;
    CancelToken cancel;
    Map<String, String> env = Map.of();
    ProcessRunner runner = new ProcessRunner();
    Duration timeout = Duration.ofSeconds(60);
    ByteArrayOutputStream outBuffer;
    Settings settings = StubCli.settings();
    List<String> settingsProblems = List.of();
    Path settingsFile;
    HostEnvironment.Locator locator;
    java.util.function.Function<DiskEvidenceStore, Integrations.EvidenceStore> wrapEvidence;

    @BeforeEach
    void setUp() throws IOException {
        tmp = Files.createTempDirectory("baton-agent-test-");
        spec = tmp.resolve("task.md");
        Files.writeString(spec, SPEC, StandardCharsets.UTF_8);
        proto = tmp.resolve("папка с пробелами");
        lock = tmp.resolve("baton.lock");
        stubDir = Files.createDirectories(tmp.resolve("stub"));
        scratch = Files.createDirectories(tmp.resolve("scratch"));
        tempBase = Files.createDirectories(tmp.resolve("tmpbase"));
        stub = new StubCli(stubDir, lock);
        cancel = new CancelToken();
    }

    @AfterEach
    void killLeftovers() {
        ProcessHandle.allProcesses()
                .filter(h -> h.pid() != ProcessHandle.current().pid())
                .filter(h -> h.info().commandLine().map(c -> c.contains("baton.agent.StubAgent")
                        && c.contains(tmp.toString())).orElse(false)) // только процессы этого теста
                .forEach(h -> {
                    h.destroyForcibly();
                    try {
                        h.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                        // ждём освобождения папок
                    }
                });
        baton.proc.TestFiles.deleteWithRetry(tmp);
    }

    static java.io.InputStream answer() {
        return new ByteArrayInputStream("да\n".getBytes(StandardCharsets.UTF_8));
    }

    static Object firstArg(Map<String, Object> inv) {
        try {
            return Json.array(inv.get("args")).get(0);
        } catch (JsonException e) {
            throw new IllegalStateException(e);
        }
    }

    String out() {
        return outBuffer.toString(StandardCharsets.UTF_8);
    }

    int run() throws Exception {
        CliConfig base = stub.config(timeout, scratch);
        Settings effective = settings;
        if (settingsFile != null) {
            effective = Settings.load(settingsFile).settings(); // файл читается один раз, как в Main
        }
        CliConfig cfg = new CliConfig(base.codex(), base.claude(), effective, settingsProblems, settingsFile,
                base.timeout(), base.scratchBase());
        outBuffer = new ByteArrayOutputStream();
        Path outFile = tmp.resolve("baton-output.txt");
        Files.deleteIfExists(outFile);
        stub.data.put("outputFile", outFile.toString());
        stub.write();
        java.io.OutputStream fileOut = new java.io.FileOutputStream(outFile.toFile());
        PrintStream out = new PrintStream(new java.io.OutputStream() {
            @Override
            public void write(int b) throws IOException {
                outBuffer.write(b);
                fileOut.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                outBuffer.write(b, off, len);
                fileOut.write(b, off, len);
            }
        }, true, StandardCharsets.UTF_8);
        baton.proc.CallLog callLog = new baton.proc.CallLog(tempBase);
        DiskEvidenceStore store = new DiskEvidenceStore(Clock.systemUTC(), callLog);
        CodexRoles codex = new CodexRoles(cfg, runner, cancel, callLog);
        Integrations.EvidenceStore evidenceForPipeline = wrapEvidence == null ? store : wrapEvidence.apply(store);
        Integrations in = new Integrations(
                codex.architect(),
                locator == null ? new HostEnvironment(runner, cancel, scratch)
                        : new HostEnvironment(runner, cancel, scratch, locator),
                new ClaudeExecutor(cfg, runner, cancel, callLog),
                new CommandChecks(runner, tempBase, cancel, store),
                codex.reviewer(),
                new TreeFingerprint(),
                evidenceForPipeline,
                new CliPreflight(cfg, runner, cancel, env, callLog));
        return BatonCli.run(new String[] {spec.toString(), proto.toString()}, answer(), out, in, lock,
                cancel);
    }

    void happyCalls() {
        stub.call(StubCli.ok(StubCli.plan("verify")))
                .call(StubCli.implementCall())
                .call(StubCli.ok(StubCli.reviewApproved()));
    }

    // ---------- успешный сквозной прогон ----------

    @Test
    void fullRunThroughRealAdaptersPassesInOrderUnderLock() throws Exception {
        happyCalls();
        assertEquals(0, run(), out());
        assertTrue(out().contains("PASS"));

        List<Map<String, Object>> inv = stub.invocations();
        List<String> order = inv.stream().map(i -> i.get("kind") + " " + firstArg(i)).toList();
        assertEquals(List.of("codex --version", "claude --version", "codex login", "claude auth",
                "codex exec", "claude -p", "codex exec"), order);
        assertTrue(inv.stream().allMatch(i -> Boolean.TRUE.equals(i.get("lockHeld"))),
                "все вызовы CLI, включая проверки, идут под замком");
        assertFalse(Files.exists(lock));
        assertTrue(out().contains("codex-cli 9.9.9") && out().contains("8.8.8 (Claude Code)"));
        assertTrue(out().contains("gpt-arch") && out().contains("claude-exec") && out().contains("gpt-rev"));
    }

    @Test
    void tasksAndPathsReachCliWithoutDistortionAndRolesAreConfigured() throws Exception {
        happyCalls();
        assertEquals(0, run(), out());
        List<Map<String, Object>> calls = stub.agentCalls();

        Map<String, Object> architect = calls.get(0);
        List<Object> aa = Json.array(architect.get("args"));
        assertTrue(Json.string(architect, "stdin").contains(SPEC), "ТЗ дошло через stdin в UTF-8");
        assertTrue(aa.containsAll(List.of("exec", "--sandbox", "read-only", "--skip-git-repo-check", "--ephemeral",
                "--output-schema", "-o", "-m", "gpt-arch", "-c", "model_reasoning_effort=high")));
        assertFalse(Files.exists(Path.of(Json.string(architect, "cwd")).resolve(".git")), "репозиторий не создаётся");

        Map<String, Object> executor = calls.get(1);
        List<Object> ea = Json.array(executor.get("args"));
        assertEquals(proto.toRealPath().toString(), Path.of(Json.string(executor, "cwd")).toRealPath().toString(),
                "Claude запускается в рабочей папке прототипа (путь с пробелами)");
        assertTrue(ea.containsAll(List.of("-p", "--output-format", "json", "--json-schema",
                "--no-session-persistence", "--permission-mode", "bypassPermissions", "--model", "claude-exec", "--effort", "medium", "--allowedTools",
                "--disallowedTools")));
        assertTrue(ea.contains("Bash(git:*)") && ea.contains("Bash"), "сборка разрешена, git запрещён");
        assertTrue(Json.string(executor, "stdin").contains(SPEC));
        assertTrue(Json.string(executor, "stdin").contains("README.md"));
        String schemaArg = (String) ea.get(ea.indexOf("--json-schema") + 1);
        assertEquals(Contracts.EXECUTOR_SCHEMA, schemaArg, "схема дошла до CLI валидным JSON, без потери кавычек");

        Map<String, Object> reviewer = calls.get(2);
        List<Object> ra = Json.array(reviewer.get("args"));
        assertTrue(ra.containsAll(List.of("--sandbox", "read-only", "--skip-git-repo-check", "--ephemeral")));
        assertEquals(proto.toRealPath().toString(), Path.of(Json.string(reviewer, "cwd")).toRealPath().toString());
        if (java.nio.charset.Charset.forName(System.getProperty("sun.jnu.encoding")).newEncoder().canEncode("п")) {
            // подставной JVM принимает аргументы в ANSI-кодировке ОС; на раннере с кодовой страницей 1252 кириллица теряется
            assertEquals(proto.toString(), ra.get(ra.indexOf("-C") + 1), "путь с пробелами и кириллицей без искажений");
        }
        assertFalse(Files.exists(proto.resolve(".git")));
    }

    @Test
    void reviewerGetsSpecPlanCheckResultsAndRunInstructionDuty() throws Exception {
        happyCalls();
        assertEquals(0, run(), out());
        String prompt = Json.string(stub.agentCalls().get(2), "stdin");
        assertTrue(prompt.contains(SPEC));
        assertTrue(prompt.contains("План: создать приложение и README"));
        assertTrue(prompt.contains("verify: PASSED"), prompt);
        assertTrue(prompt.contains("README.md") && prompt.contains("блокирующее замечание"), prompt);
        assertTrue(prompt.contains("запустить именно этот прототип"));
    }

    @Test
    void checkJournalAndEvidenceAreWrittenForRealRun() throws Exception {
        happyCalls();
        assertEquals(0, run(), out());
        Path evidence = tmp.resolve("папка с пробелами.baton");
        try (var runs = Files.list(evidence)) {
            Path folder = runs.findFirst().orElseThrow();
            assertTrue(Files.readString(folder.resolve("checks.txt")).contains("== verify — PASSED"));
            assertTrue(Files.readString(folder.resolve("review.txt")).contains("Принять"));
        }
    }

    // ---------- окружение ----------

    @Test
    void missingHostToolStopsBeforeApprovalAndExecutor() throws Exception {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("id", "verify");
        check.put("executable", "нет-такого-инструмента-xyz");
        check.put("args", List.of());
        check.put("timeoutSeconds", 30L);
        stub.call(StubCli.ok(StubCli.planWith(List.of(check))));
        assertEquals(1, run(), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе ENVIRONMENT"), out());
        assertTrue(out().contains("нет-такого-инструмента-xyz"));
        assertFalse(out().contains("Утвердить план"));
        assertEquals(1, stub.agentCalls().size(), "исполнитель не запускался");
        assertFalse(Files.exists(proto));
    }

    @Test
    void futureProjectFileDoesNotBlockApprovalAndIsCheckedAfterImplementation() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("id", "verify");
        check.put("executable", "mvnw.cmd");
        check.put("args", List.of("verify"));
        check.put("timeoutSeconds", 30L);
        stub.call(StubCli.ok(StubCli.planWith(List.of(check))));
        Map<String, Object> writes = new LinkedHashMap<>();
        writes.put("README.md", "# X\n\nЗапуск: mvnw.cmd verify\n");
        writes.put("mvnw.cmd", "@echo off\r\nexit /b 0\r\n");
        stub.call(StubCli.with(StubCli.ok(StubCli.executorDone()), "writes", writes));
        stub.call(StubCli.ok(StubCli.reviewApproved()));
        assertEquals(0, run(), out());
    }

    @Test
    void missingProjectFileAfterImplementationIsTechnicalStopWithoutFix() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("id", "verify");
        check.put("executable", "mvnw.cmd");
        check.put("args", List.of("verify"));
        check.put("timeoutSeconds", 30L);
        stub.call(StubCli.ok(StubCli.planWith(List.of(check)))).call(StubCli.implementCall());
        assertEquals(1, run(), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе CHECKS"), out());
        assertEquals(2, stub.agentCalls().size(), "исправление не запускалось");
    }

    // ---------- подписки ----------

    @ParameterizedTest
    @ValueSource(strings = {"OPENAI_API_KEY", "CODEX_API_KEY", "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN"})
    void apiKeyInEnvironmentStopsBeforeAnyCliCallWithoutLeakingValue(String key) throws Exception {
        env = Map.of(key, "sk-СЕКРЕТНОЕ-ЗНАЧЕНИЕ-12345");
        happyCalls();
        assertEquals(1, run(), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе CLI") && out().contains(key), out());
        assertFalse(out().contains("СЕКРЕТНОЕ"), "значение ключа не выводится");
        assertTrue(stub.invocations().isEmpty(), "ни один CLI не запускался");
        assertFalse(Files.exists(lock));
    }

    @Test
    void codexNotLoggedInWithChatGptStops() throws Exception {
        stub.data.put("codexAuth", "Logged in using an API key");
        happyCalls();
        assertEquals(1, run(), out());
        assertTrue(out().contains("подписку ChatGPT"), out());
        assertEquals(0, stub.agentCalls().size());
    }

    @Test
    void claudeApiAuthMethodOrLoggedOutStops() throws Exception {
        stub.data.put("claudeAuth", Map.of("loggedIn", true, "authMethod", "api_key", "apiProvider", "firstParty"));
        happyCalls();
        assertEquals(1, run(), out());
        assertTrue(out().contains("не через подписку"), out());
        assertEquals(0, stub.agentCalls().size());
    }

    // ---------- UNABLE, вопрос и сбои ролей ----------

    @Test
    void architectUnableStopsWithReason() throws Exception {
        Map<String, Object> p = StubCli.plan("verify");
        p.put("status", "unable");
        p.put("message", "задание противоречиво");
        stub.call(StubCli.ok(p));
        assertEquals(1, run(), out());
        assertTrue(out().contains("UNABLE") && out().contains("задание противоречиво"), out());
        assertFalse(out().contains("Утвердить план"));
    }

    @Test
    void executorUnableAndQuestionStopWithReasonAndKeepPartialWork() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify")));
        Map<String, Object> u = StubCli.executorDone();
        u.put("status", "unable");
        u.put("message", "нет доступа к сети");
        stub.call(StubCli.with(StubCli.ok(u), "writes", Map.of("partial.txt", "часть")));
        assertEquals(1, run(), out());
        assertTrue(out().contains("UNABLE") && out().contains("нет доступа к сети"), out());
        assertEquals("часть", Files.readString(proto.resolve("partial.txt")));
        assertEquals(2, stub.agentCalls().size());
    }

    @Test
    void executorQuestionStopsAndAsksToStartNewRun() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify")));
        Map<String, Object> q = StubCli.executorDone();
        q.put("status", "question");
        q.put("message", "какую БД использовать?");
        stub.call(StubCli.ok(q));
        assertEquals(1, run(), out());
        assertTrue(out().contains("какую БД использовать?") && out().contains("новой или другой пустой папке"));
    }

    @Test
    void reviewerUnableStopsWithReason() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify"))).call(StubCli.implementCall());
        stub.call(StubCli.ok(StubCli.review("UNABLE", "нет доступа к файлам", false, null)));
        assertEquals(1, run(), out());
        assertTrue(out().contains("UNABLE") && out().contains("нет доступа к файлам"), out());
        assertFalse(out().contains("PASS\n"));
    }

    /** Сбои каждой роли: роль 0 — архитектор, 1 — исполнитель, 2 — ревьюер. */
    @ParameterizedTest
    @CsvSource({
        "0, exit", "1, exit", "2, exit",
        "0, hang", "1, hang", "2, hang",
        "0, truncated", "1, truncated", "2, truncated",
        "0, garbage", "1, garbage", "2, garbage",
        "0, noFile", "2, noFile",
        "1, claudeError", "1, claudeMaxTokens", "1, claudeNoStructured", "1, claudeBadTypes"})
    void technicalFailuresOfAnyRoleStopRunWithoutFixAndPass(int role, String failure) throws Exception {
        timeout = failure.equals("hang") ? Duration.ofSeconds(6) : Duration.ofSeconds(90);
        Map<String, Object>[] good = goodCalls();
        for (int i = 0; i < 3; i++) {
            stub.call(i == role ? failure(role, failure) : good[i]);
        }
        assertEquals(1, run(), out());
        assertFalse(out().contains("PASS\n"));
        assertTrue(out().contains("ОСТАНОВКА"), out());
        assertEquals(role + 1, stub.agentCalls().size(), "дальнейшие роли не вызывались");
        assertFalse(Files.exists(lock), "остановка подтверждена — замок снят");
        assertFalse(out().contains("[FIX]"), "раунд исправления не расходуется");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object>[] goodCalls() {
        return new Map[] {StubCli.ok(StubCli.plan("verify")), StubCli.implementCall(),
            StubCli.ok(StubCli.reviewApproved())};
    }

    private Map<String, Object> failure(int role, String kind) {
        boolean codex = role != 1;
        return switch (kind) {
            case "exit" -> StubCli.with(StubCli.with(StubCli.mode("exit"), "code", 3L), "stderr", "сбой CLI");
            case "hang" -> StubCli.mode("hang");
            case "truncated" -> StubCli.with(StubCli.mode("raw"), "text",
                    codex ? "{\"verdict\":\"APPROVED\",\"conclusion\":\"Прин" : "{\"type\":\"result\",\"subtype\":\"suc");
            case "garbage" -> StubCli.with(StubCli.mode("raw"), "text", "это не JSON");
            case "noFile" -> StubCli.mode("noFile");
            case "claudeError" -> StubCli.with(StubCli.mode("raw"), "text",
                    "{\"type\":\"result\",\"subtype\":\"error_max_turns\",\"is_error\":true}");
            case "claudeMaxTokens" -> StubCli.with(StubCli.mode("raw"), "text",
                    "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"stop_reason\":\"max_tokens\","
                            + "\"structured_output\":{\"status\":\"done\",\"message\":\"обрезано\"}}");
            case "claudeBadTypes" -> StubCli.with(StubCli.mode("raw"), "text",
                    "{\"type\":\"assistant\",\"subtype\":\"success\",\"is_error\":\"true\","
                            + "\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}");
            case "claudeNoStructured" -> StubCli.with(StubCli.mode("raw"), "text",
                    "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"готово\"}");
            default -> throw new IllegalArgumentException(kind);
        };
    }

    @Test
    void wellFormedJsonWithWrongShapeIsRejectedEvenWithCodeZero() throws Exception {
        stub.call(StubCli.ok(Map.of("text", "нет обязательных полей")));
        assertEquals(1, run(), out());
        assertTrue(out().contains("некорректный ответ"), out());
    }

    @Test
    void startFailureOfCliIsTechnicalStop() throws Exception {
        happyCalls();
        CliConfig cfg = stub.config(timeout, scratch);
        outBuffer = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBuffer, true, StandardCharsets.UTF_8);
        CliConfig broken = CliConfig.of(List.of("нет-такого-codex-xyz"), cfg.claude(), StubCli.settings(), timeout, scratch);
        Integrations in = new Integrations(null, null, null, null, null, null, null,
                new CliPreflight(broken, runner, cancel, Map.of()));
        assertEquals(1, BatonCli.run(new String[] {spec.toString(), proto.toString()}, answer(), out,
                in, lock, cancel));
        assertTrue(out().contains("Codex CLI недоступен"), out());
    }

    // ---------- неподтверждённая остановка и Ctrl+C ----------

    @Test
    void validJsonDoesNotHelpWhenProcessTreeStopIsNotConfirmed() throws Exception {
        runner = new ProcessRunner(handles -> { }, Duration.ofMillis(500));
        stub.calls.clear();
        stub.call(StubCli.with(StubCli.ok(StubCli.plan("verify")), "mode", "okThenSpawn"));
        assertEquals(1, run(), out());
        assertTrue(Files.exists(lock), "замок остаётся");
        assertTrue(out().contains("Замок оставлен: " + lock), out());
        assertFalse(out().contains("Утвердить план"), "корректный JSON не ведёт к следующему этапу");
        assertEquals(1, stub.agentCalls().size());
    }

    @Test
    void cancelDuringRealCallStopsRunKillsTreeAndReleasesLock() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify")));
        stub.call(StubCli.mode("hang"));
        Thread.ofVirtual().start(() -> {
            try {
                while (stub.agentCallsSafe() < 2) {
                    Thread.sleep(100);
                }
                Thread.sleep(500);
            } catch (Exception ignored) {
                Thread.currentThread().interrupt();
            }
            cancel.cancel();
        });
        assertEquals(1, run(), out());
        assertTrue(out().contains("отмена"), out());
        assertFalse(Files.exists(lock), "остановка подтверждена — замок снят");
        assertEquals(2, stub.agentCalls().size());
        assertTrue(Files.exists(proto), "рабочая папка сохранена");
    }

    @Test
    void cancelDuringCliPreflightStopsRun() throws Exception {
        stub.data.put("hangVersion", true);
        happyCalls();
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(2500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            cancel.cancel();
        });
        assertEquals(1, run(), out());
        assertTrue(out().contains("отмена") && out().contains("ОСТАНОВКА на этапе CLI"), out());
        assertFalse(Files.exists(lock));
        assertEquals(0, stub.agentCalls().size());
    }

    @Test
    void cancelWithUnconfirmedTreeKeepsLockAndPath() throws Exception {
        runner = new ProcessRunner(handles -> { }, Duration.ofMillis(500));
        stub.data.put("hangVersion", true);
        happyCalls();
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(2500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            cancel.cancel();
        });
        assertEquals(1, run(), out());
        assertTrue(Files.exists(lock));
        assertTrue(out().contains("Замок оставлен: " + lock), out());
    }

    // ---------- исправления ----------

    @Test
    void checkDefectRunsFixOnceThenPasses() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("flag", "require", "ok.flag", "7")))
                .call(StubCli.implementCall())
                .call(StubCli.with(StubCli.ok(StubCli.executorDone()), "writes", Map.of("ok.flag", "x")))
                .call(StubCli.ok(StubCli.reviewApproved()));
        assertEquals(0, run(), out());
        List<Map<String, Object>> calls = stub.agentCalls();
        assertEquals(4, calls.size());
        String fixPrompt = Json.string(calls.get(2), "stdin");
        assertTrue(fixPrompt.contains("flag") && fixPrompt.contains("код 7"), fixPrompt);
        assertTrue(fixPrompt.contains(SPEC) && fixPrompt.contains("План: создать приложение"));
    }

    @Test
    void blockingReviewFindingRunsFixThenReReviews() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify"))).call(StubCli.implementCall());
        stub.call(StubCli.ok(StubCli.review("CHANGES_REQUIRED", "README формальный", true,
                "README без инструкции запуска")));
        stub.call(StubCli.ok(StubCli.executorDone()));
        stub.call(StubCli.ok(StubCli.reviewApproved()));
        assertEquals(0, run(), out());
        String fixPrompt = Json.string(stub.agentCalls().get(3), "stdin");
        assertTrue(fixPrompt.contains("README без инструкции запуска"), fixPrompt);
    }


    // ---------- 2б, доработка: типы ответа, лимит подписки, модели, Python ----------

    @Test
    void claudeResponseWithUnknownTypeAndStringIsErrorIsTechnicalStopEvenWithNestedDone() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify")));
        stub.call(StubCli.with(StubCli.mode("raw"), "text",
                "{\"type\":\"assistant\",\"subtype\":\"success\",\"is_error\":\"true\","
                        + "\"structured_output\":{\"status\":\"done\",\"message\":\"готово\"}}"));
        stub.call(StubCli.ok(StubCli.reviewApproved()));
        assertEquals(1, run(), out());
        assertTrue(out().contains("некорректный или усечённый ответ"), out());
        assertFalse(out().contains("PASS\n"));
        assertEquals(2, stub.agentCalls().size());
    }

    @Test
    void subscriptionLimitOnFixStopsWithReasonAndDoesNotSpendRound() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("flag", "require", "ok.flag", "7"))).call(StubCli.implementCall());
        stub.call(StubCli.with(StubCli.with(StubCli.mode("exit"), "code", 1L), "stderr",
                "Claude AI usage limit reached|1764000000"));
        assertEquals(1, run(), out());
        assertTrue(out().contains("подписочный лимит"), out());
        assertTrue(out().contains("использовано исправлений: 0 из 2"), out());
        assertFalse(out().contains("PASS\n"));
        assertEquals(3, stub.agentCalls().size(), "ревьюер не вызывался");
    }

    @Test
    void claudeLimitReportedAsJsonErrorWithExitCodeZeroIsSubscriptionStop() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify")));
        stub.call(StubCli.with(StubCli.mode("raw"), "text",
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,"
                        + "\"result\":\"Claude AI usage limit reached|1764000000\"}"));
        assertEquals(1, run(), out());
        assertTrue(out().contains("подписочный лимит"), out());
    }

    @Test
    void codexLimitOnArchitectIsSubscriptionStop() throws Exception {
        stub.call(StubCli.with(StubCli.with(StubCli.mode("exit"), "code", 1L), "stderr",
                "You've hit your usage limit. Try again later."));
        assertEquals(1, run(), out());
        assertTrue(out().contains("подписочный лимит"), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе PLAN"), out());
    }

    @Test
    void everyCallGetsExplicitSettingsOfItsRoleIncludingFixAndReReview() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("flag", "require", "ok.flag", "7"))).call(StubCli.implementCall())
                .call(StubCli.with(StubCli.ok(StubCli.executorDone()), "writes", Map.of("ok.flag", "x")))
                .call(StubCli.ok(StubCli.review("CHANGES_REQUIRED", "правки", true, "дефект ревью")))
                .call(StubCli.ok(StubCli.executorDone()))
                .call(StubCli.ok(StubCli.reviewApproved()));
        assertEquals(0, run(), out());
        List<Map<String, Object>> calls = stub.agentCalls();
        assertEquals(6, calls.size());
        // 0 архитектор, 1 реализация, 2 исправление по проверке, 3 ревью, 4 исправление по ревью, 5 повторное ревью
        for (int i : new int[] {0}) {
            assertCodex(calls.get(i), "gpt-arch", "high", "архитектор");
        }
        for (int i : new int[] {3, 5}) {
            assertCodex(calls.get(i), "gpt-rev", "xhigh", "ревьюер, вызов " + i);
        }
        for (int i : new int[] {1, 2, 4}) {
            List<Object> a = Json.array(calls.get(i).get("args"));
            assertEquals("claude-exec", a.get(a.indexOf("--model") + 1), "исполнитель, вызов " + i);
            assertEquals("medium", a.get(a.indexOf("--effort") + 1), "исполнитель, вызов " + i);
        }
    }

    // ---------- этап 3: полный вывод CLI при сбое и записи ревью ----------

    private static final int FLOOD = 600_000; // больше прежнего буфера запускателя (262 144 символа)

    private Path evidenceFolder() throws IOException {
        try (var s = Files.list(tmp.resolve("папка с пробелами.baton"))) {
            return s.filter(Files::isDirectory).findFirst().orElseThrow();
        }
    }

    private String cliFile(String stage, String stream) throws IOException {
        try (var s = Files.list(evidenceFolder())) {
            Path f = s.filter(p -> p.getFileName().toString()
                    .matches("cli-\\d+-" + stage + "-.*\\." + stream + "\\.txt")).findFirst().orElseThrow(
                            () -> new AssertionError("нет файла " + stage + "/" + stream + " в " + out()));
            return Files.readString(f, StandardCharsets.UTF_8);
        }
    }

    private void assertBothStreamsComplete(String stage) throws IOException {
        String so = cliFile(stage, "stdout");
        String se = cliFile(stage, "stderr");
        assertTrue(so.contains("НАЧАЛО-STDOUT") && so.contains("КОНЕЦ-STDOUT") && so.length() > FLOOD, "stdout " + stage);
        assertTrue(se.contains("НАЧАЛО-STDERR") && se.contains("КОНЕЦ-STDERR") && se.length() > FLOOD, "stderr " + stage);
        assertTrue(out().contains("cli-") && out().contains(".stdout.txt") && out().contains(".stderr.txt"),
                "терминал показывает пути: " + out());
    }

    private static Map<String, Object> flooded(Map<String, Object> behavior) {
        behavior.put("flood", (long) FLOOD);
        return behavior;
    }

    @ParameterizedTest
    @CsvSource({"0, PLAN", "1, EXECUTE", "2, REVIEW"})
    void nonZeroExitKeepsBothStreamsFullyBeyondOldBuffer(int role, String stage) throws Exception {
        Map<String, Object>[] good = goodCalls();
        for (int i = 0; i < 3; i++) {
            stub.call(i == role ? flooded(StubCli.with(StubCli.with(StubCli.mode("exit"), "code", 3L), "stderr",
                    "сбой CLI")) : good[i]);
        }
        assertEquals(1, run(), out());
        assertBothStreamsComplete(stage);
        assertTrue(out().contains("код выхода 3"), "исходная причина показана: " + out());
        assertFalse(out().contains("PASS\n"));
        if (role == 0) {
            assertFalse(Files.exists(proto), "целевая папка при раннем сбое не создана");
        }
    }

    @ParameterizedTest
    @CsvSource({"0, PLAN", "1, EXECUTE", "2, REVIEW"})
    void parseErrorWithExitCodeZeroKeepsBothStreams(int role, String stage) throws Exception {
        Map<String, Object>[] good = goodCalls();
        for (int i = 0; i < 3; i++) {
            stub.call(i == role ? flooded(StubCli.with(StubCli.mode("raw"), "text", "это не JSON")) : good[i]);
        }
        assertEquals(1, run(), out());
        assertBothStreamsComplete(stage);
        assertTrue(out().contains("некорректн"), out());
        assertFalse(out().contains("PASS\n"));
    }

    @Test
    void timeoutKeepsAvailableOutputAndGivesNoPass() throws Exception {
        timeout = Duration.ofSeconds(6);
        stub.call(StubCli.ok(StubCli.plan("verify")));
        stub.call(flooded(StubCli.mode("hang")));
        assertEquals(1, run(), out());
        assertTrue(out().contains("таймаут"), out());
        assertBothStreamsComplete("EXECUTE");
        assertFalse(out().contains("PASS\n"));
    }

    @Test
    void cancelKeepsAvailableOutputAndGivesNoPass() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify")));
        stub.call(flooded(StubCli.mode("hang")));
        Thread.ofVirtual().start(() -> {
            try {
                while (stub.agentCallsSafe() < 2) {
                    Thread.sleep(100);
                }
                Thread.sleep(1500);
            } catch (Exception ignored) {
                Thread.currentThread().interrupt();
            }
            cancel.cancel();
        });
        assertEquals(1, run(), out());
        assertTrue(out().contains("отмена"), out());
        assertBothStreamsComplete("EXECUTE");
        assertFalse(out().contains("PASS\n"));
    }

    @Test
    void earlyAuthFailureOnCliStageKeepsOutputBesideTargetWithoutCreatingIt() throws Exception {
        stub.data.put("codexAuth", "Not logged in");
        happyCalls();
        assertEquals(1, run(), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе CLI"), out());
        assertTrue(cliFile("CLI", "stderr").contains("Not logged in"));
        assertFalse(Files.exists(proto), "целевая папка не создана");
        assertTrue(out().contains(".stderr.txt"), out());
        assertEquals(0, stub.agentCalls().size());
    }

    @Test
    void unconfirmedTreeSavesOutputKeepsLockAndStopsBeforeNextStage() throws Exception {
        runner = new ProcessRunner(handles -> { }, Duration.ofMillis(500));
        stub.call(flooded(StubCli.with(StubCli.ok(StubCli.plan("verify")), "mode", "okThenSpawn")));
        assertEquals(1, run(), out());
        assertTrue(Files.exists(lock));
        assertTrue(out().contains("Замок оставлен: " + lock), out());
        assertFalse(out().contains("Утвердить план"));
        assertTrue(cliFile("PLAN", "stdout").contains("КОНЕЦ-STDOUT"));
        assertFalse(Files.exists(proto));
    }

    @Test
    void evidenceWriteFailureNeitherHidesReasonNorReleasesLock() throws Exception {
        runner = new ProcessRunner(handles -> { }, Duration.ofMillis(500));
        wrapEvidence = store -> new Integrations.EvidenceStore() {
            @Override
            public java.util.Set<Integrations.Artifact> save(Path dir, Integrations.Evidence evidence)
                    throws Exception {
                return store.save(dir, evidence);
            }

            @Override
            public List<String> saveCliOutput(Path dir) {
                throw new IllegalStateException("диск недоступен");
            }
        };
        stub.call(flooded(StubCli.with(StubCli.ok(StubCli.plan("verify")), "mode", "okThenSpawn")));
        assertEquals(1, run(), out());
        assertTrue(out().contains("остановка процессов не подтверждена"), "исходная причина: " + out());
        assertTrue(out().contains("Не удалось сохранить полный вывод CLI: диск недоступен"), out());
        assertTrue(Files.exists(lock), "замок остаётся");
        assertTrue(out().contains("Замок оставлен: " + lock), out());
    }

    @Test
    void validUnableAndBlockingReviewAreNormalAnswersWithoutCliFailureFiles() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify"))).call(StubCli.implementCall());
        stub.call(StubCli.ok(StubCli.review("CHANGES_REQUIRED", "правки", true, "дефект")));
        stub.call(StubCli.ok(StubCli.executorDone()));
        stub.call(StubCli.ok(StubCli.review("UNABLE", "нет доступа к файлам", false, null)));
        assertEquals(1, run(), out());
        assertTrue(out().contains("UNABLE"), out());
        try (var s = Files.list(evidenceFolder())) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith("cli-")), "файлов сбоя CLI нет");
        }
        assertFalse(out().contains("Полный вывод CLI"), out());
    }

    @Test
    void everyReviewIsSavedWithCycleSpecHashAndFingerprint() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify"))).call(StubCli.implementCall());
        stub.call(StubCli.ok(StubCli.review("CHANGES_REQUIRED", "README формальный", true,
                "README без инструкции запуска")));
        stub.call(StubCli.ok(StubCli.executorDone()));
        stub.call(StubCli.ok(StubCli.reviewApproved()));
        assertEquals(0, run(), out());
        Path reviews = evidenceFolder().resolve("reviews");
        String first = Files.readString(reviews.resolve("review-cycle-01.txt"), StandardCharsets.UTF_8);
        String second = Files.readString(reviews.resolve("review-cycle-02.txt"), StandardCharsets.UTF_8);
        String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(SPEC.getBytes(StandardCharsets.UTF_8)));
        String fingerprint = Files.readString(evidenceFolder().resolve("fingerprint.txt")).strip();
        for (String text : List.of(first, second)) {
            assertTrue(text.contains(spec.toString()) && text.contains(sha), text);
            assertTrue(text.contains("Отпечаток проверенного прототипа: "), text);
        }
        assertTrue(first.contains("Цикл ревью: 1") && first.contains("CHANGES_REQUIRED")
                && first.contains("[блокирующее] README без инструкции запуска"), first);
        assertTrue(second.contains("Цикл ревью: 2") && second.contains("APPROVED"), second);
        assertTrue(second.contains("Отпечаток проверенного прототипа: " + fingerprint), "итоговый отпечаток");
        assertTrue(Files.size(evidenceFolder().resolve("review.txt")) > 0, "итоговое ревью в привычном месте");
    }

    // ---------- ревью 1 из 3: история ревью, повреждённый UTF-8, запрет записи в .git ----------

    /** Хранилище, у которого запись ревью заданного цикла падает (fail) или молча не выполняется (skip). */
    private static Integrations.EvidenceStore reviewRecordFault(DiskEvidenceStore store, int cycle, boolean fail) {
        return new Integrations.EvidenceStore() {
            @Override
            public java.util.Set<Integrations.Artifact> save(Path dir, Integrations.Evidence evidence)
                    throws Exception {
                return store.save(dir, evidence);
            }

            @Override
            public void saveStopped(Path dir, Integrations.StoppedEvidence stopped) throws Exception {
                store.saveStopped(dir, stopped);
            }

            @Override
            public void saveReview(Path dir, Integrations.ReviewRecord record) throws Exception {
                if (record.cycle() == cycle) {
                    if (fail) {
                        throw new IOException("диск недоступен для записи ревью");
                    }
                    return; // запись молча потеряна
                }
                store.saveReview(dir, record);
            }

            @Override
            public List<Integer> missingReviewRecords(Path dir, java.util.Collection<Integer> cycles)
                    throws Exception {
                return store.missingReviewRecords(dir, cycles);
            }

            @Override
            public List<String> saveCliOutput(Path dir) {
                return store.saveCliOutput(dir);
            }
        };
    }

    private void blockingThenApprovedReview() {
        stub.call(StubCli.ok(StubCli.plan("verify"))).call(StubCli.implementCall());
        stub.call(StubCli.ok(StubCli.review("CHANGES_REQUIRED", "README формальный", true, "README без запуска")));
        stub.call(StubCli.ok(StubCli.executorDone()));
        stub.call(StubCli.ok(StubCli.reviewApproved()));
    }

    @Test
    void failedWriteOfFirstBlockingReviewRecordStopsBeforeFixWithCycleAndNoPass() throws Exception {
        wrapEvidence = store -> reviewRecordFault(store, 1, true);
        blockingThenApprovedReview();
        assertEquals(1, run(), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе REVIEW"), out());
        assertTrue(out().contains("цикл 1") && out().contains("диск недоступен для записи ревью"), out());
        assertFalse(out().contains("[FIX]"), "исправление не запускалось");
        assertFalse(out().contains("PASS\n"));
        assertEquals(3, stub.agentCalls().size(), "архитектор, исполнитель и одно ревью");
    }

    @Test
    void silentlyLostReviewRecordOfEarlierCycleBlocksPassBeforeSave() throws Exception {
        wrapEvidence = store -> reviewRecordFault(store, 1, false);
        blockingThenApprovedReview();
        assertEquals(1, run(), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе SAVE"), out());
        assertTrue(out().contains("записи ревью") && out().contains("[1]"), out());
        assertFalse(out().contains("PASS\n"));
    }

    @ParameterizedTest
    @CsvSource({"0, PLAN", "2, REVIEW"})
    void unreadableUtf8InCodexFinalFileKeepsBothStreamsAndStopsTechnically(int role, String stage) throws Exception {
        Map<String, Object>[] good = goodCalls();
        for (int i = 0; i < 3; i++) {
            stub.call(i == role ? flooded(StubCli.mode("badUtf8")) : good[i]);
        }
        assertEquals(1, run(), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе " + stage), out());
        assertBothStreamsComplete(stage);
        assertFalse(out().contains("PASS\n"));
        assertFalse(out().contains("[FIX]"), "раунд исправления не расходуется");
    }

    @Test
    void unreadableFinalFileOfAnyKindMarksCallFailedAndKeepsItsCapture() throws Exception {
        baton.proc.CallLog log = new baton.proc.CallLog(scratch);
        AgentProcess process = new AgentProcess(runner, new CancelToken(), log);
        process.beginForTest("PLAN", "архитектор");
        Path notAFile = Files.createDirectories(scratch.resolve("as-dir"));
        AgentFailure e = org.junit.jupiter.api.Assertions.assertThrows(AgentFailure.class, () -> CodexRoles.readFinal(process, notAFile, "архитектор"));
        assertTrue(e.getMessage().contains("не прочитан"), e.getMessage());
        assertEquals(1, log.failed().size(), "вызов помечен сбойным");
    }

    @Test
    void claudeArgumentsForbidWritingAnywhereInGitDirectoriesButKeepMvnAndGitCommandBans() throws Exception {
        CliConfig cfg = CliConfig.of(List.of("codex"), List.of("claude"), StubCli.settings(), Duration.ofSeconds(5),
                scratch);
        List<String> args = ClaudeExecutor.arguments(cfg);
        List<String> denied = args.subList(args.indexOf("--disallowedTools") + 1, args.size());
        for (String rule : List.of("Edit(**/.git/**)", "Write(**/.git/**)", "Edit(//**/.git/**)",
                "Write(//**/.git/**)", "Bash(git:*)", "Bash(git *)", "PowerShell(git:*)", "PowerShell(git *)")) {
            assertTrue(denied.contains(rule), rule + " в " + denied);
        }
        assertTrue(denied.stream().noneMatch(r -> r.contains(".mvn")), "запись в .mvn не запрещается");
        List<String> allowed = args.subList(args.indexOf("--allowedTools") + 1, args.indexOf("--disallowedTools"));
        assertTrue(allowed.containsAll(List.of("Edit", "Write", "Bash", "PowerShell")));
        assertEquals("bypassPermissions", args.get(args.indexOf("--permission-mode") + 1));
    }

    private static void assertCodex(Map<String, Object> call, String model, String reasoning, String who)
            throws JsonException {
        List<Object> a = Json.array(call.get("args"));
        assertEquals(model, a.get(a.indexOf("-m") + 1), who);
        assertEquals("model_reasoning_effort=" + reasoning, a.get(a.indexOf("-c") + 1), who);
    }

    @Test
    void startupShowsAllSixValuesBeforeFirstCliCallAndPlan() throws Exception {
        happyCalls();
        assertEquals(0, run(), out());
        String o = out();
        for (String v : List.of("gpt-arch", "high", "claude-exec", "medium", "gpt-rev", "xhigh")) {
            assertTrue(o.contains(v), v);
        }
        assertTrue(o.indexOf("gpt-rev") < o.indexOf("Codex CLI: codex-cli"), "настройки раньше версий CLI");
        assertTrue(o.indexOf("gpt-arch") < o.indexOf("[PLAN]"));
    }

    @Test
    void settingsAreShownBeforeTheFirstProcessIsLaunched() throws Exception {
        happyCalls();
        assertEquals(0, run(), out());
        List<Map<String, Object>> inv = stub.invocations();
        assertEquals("codex", inv.get(0).get("kind"));
        assertEquals(List.of("--version"), Json.array(inv.get(0).get("args")));
        String seenByFirstProcess = Json.string(inv.get(0), "outputSoFar");
        for (String v : List.of("gpt-arch", "high", "claude-exec", "medium", "gpt-rev", "xhigh")) {
            assertTrue(seenByFirstProcess.contains(v), "к запуску первого процесса уже выведено: " + v);
        }
        assertTrue(seenByFirstProcess.contains("[LOCK]"), "настройки показаны после захвата замка");
        assertFalse(seenByFirstProcess.contains("Codex CLI: codex-cli"), "версии ещё не выводились");
    }

    @Test
    void invalidSettingsStopBeforeAnyCliCallShowingEveryProblem() throws Exception {
        settings = null;
        settingsProblems = List.of("файл настроек не найден: X", "у роли «ревьюер» недопустимый reasoning «bogus»");
        happyCalls();
        assertEquals(1, run(), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе CLI"), out());
        assertTrue(out().contains("файл настроек не найден: X") && out().contains("bogus"), out());
        assertTrue(stub.invocations().isEmpty(), "ни один CLI не запускался");
        assertFalse(Files.exists(lock));
        assertFalse(out().contains("[PLAN]"));
    }

    @Test
    void settingsFileEditedDuringRunDoesNotChangeTheRunButNextRunSeesIt() throws Exception {
        Path file = tmp.resolve("settings.json");
        String original = "{\"architect\":{\"model\":\"gpt-arch\",\"reasoning\":\"high\"},"
                + "\"executor\":{\"model\":\"claude-exec\",\"reasoning\":\"medium\"},"
                + "\"reviewer\":{\"model\":\"gpt-rev\",\"reasoning\":\"xhigh\"}}";
        Files.writeString(file, original);
        settingsFile = file;
        stub.data.put("editFile", Map.of("file", file.toString(), "content",
                original.replace("gpt-rev", "gpt-CHANGED").replace("claude-exec", "claude-CHANGED")));
        happyCalls();
        assertEquals(0, run(), out());
        List<Map<String, Object>> calls = stub.agentCalls();
        List<Object> exec = Json.array(calls.get(1).get("args"));
        List<Object> rev = Json.array(calls.get(2).get("args"));
        assertEquals("claude-exec", exec.get(exec.indexOf("--model") + 1), "правка файла не применена к текущему прогону");
        assertEquals("gpt-rev", rev.get(rev.indexOf("-m") + 1));
        assertTrue(Files.readString(file).contains("gpt-CHANGED"), "файл действительно изменён во время прогона");
        Settings next = Settings.load(file).settings();
        assertEquals("gpt-CHANGED", next.reviewer().model(), "следующий запуск увидит новые значения");
    }

    @Test
    void microsoftStorePythonStubStopsBeforeApprovalAndExecutor() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path stubDirPy = Files.createDirectories(tmp.resolve("pystub"));
        Path storeStub = stubDirPy.resolve("python.cmd");
        Files.writeString(storeStub, "@echo off\r\necho Python was not found; run without arguments to install "
                + "from the Microsoft Store 1>&2\r\nexit /b 9009\r\n");
        locator = exe -> List.of(storeStub);
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("id", "tests");
        check.put("executable", "python");
        check.put("args", List.of("-m", "pytest"));
        check.put("timeoutSeconds", 30L);
        stub.call(StubCli.ok(StubCli.planWith(List.of(check)))).call(StubCli.implementCall());
        assertEquals(1, run(), out());
        assertTrue(out().contains("ОСТАНОВКА на этапе ENVIRONMENT") && out().contains("Microsoft Store"), out());
        assertFalse(out().contains("Утвердить план"));
        assertEquals(1, stub.agentCalls().size(), "исполнитель не запускался");
    }

    @Test
    void workingPythonDoesNotStopApproval() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path real = Files.createDirectories(tmp.resolve("pyreal")).resolve("python.cmd");
        Files.writeString(real, "@echo off\r\necho Python 3.12.1\r\nexit /b 0\r\n");
        locator = exe -> List.of(real);
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("id", "tests");
        check.put("executable", "python");
        check.put("args", List.of("-m", "pytest"));
        check.put("timeoutSeconds", 30L);
        stub.call(StubCli.ok(StubCli.planWith(List.of(check))));
        stub.call(StubCli.implementCall());
        run();
        assertTrue(out().contains("Утвердить план"), out());
        assertTrue(stub.agentCalls().size() >= 2, "после утверждения исполнитель запущен");
    }

    @Test
    void claudeStopReasonOfWrongTypeIsTechnicalStopEvenWithNestedDone() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify")));
        stub.call(StubCli.with(StubCli.mode("raw"), "text",
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"stop_reason\":7,"
                        + "\"structured_output\":{\"status\":\"done\",\"message\":\"готово\"}}"));
        assertEquals(1, run(), out());
        assertTrue(out().contains("некорректный или усечённый ответ"), out());
        assertFalse(out().contains("PASS\n"));
        assertEquals(2, stub.agentCalls().size());
    }

    @Test
    void claudeStructuredOutputWithExtraFieldIsTechnicalStopEvenWithNestedDone() throws Exception {
        stub.call(StubCli.ok(StubCli.plan("verify")));
        stub.call(StubCli.with(StubCli.mode("raw"), "text",
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"stop_reason\":\"end_turn\","
                        + "\"structured_output\":{\"status\":\"done\",\"message\":\"готово\",\"extra\":true}}"));
        assertEquals(1, run(), out());
        assertTrue(out().contains("некорректный или усечённый ответ"), out());
        assertFalse(out().contains("PASS\n"));
        assertEquals(2, stub.agentCalls().size());
    }
}
