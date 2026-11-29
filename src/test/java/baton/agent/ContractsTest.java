package baton.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import baton.pipeline.Integrations.AgentOutcome;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.Verdict;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ContractsTest {

    static final String PLAN = "{\"status\":\"ready\",\"message\":\"\",\"text\":\"План\","
            + "\"externalReviewRecommended\":true,\"checks\":[{\"id\":\"unit tests\",\"executable\":\"mvnw.cmd\","
            + "\"args\":[\"verify\",\"a b\"],\"timeoutSeconds\":600}]}";

    @Test
    void parsesPlanWithCommandArrayAndTimeout() throws Exception {
        Plan p = Contracts.parsePlan(PLAN);
        assertEquals("План", p.text());
        assertTrue(p.externalReviewRecommended());
        assertEquals("unit tests", p.checks().get(0).id());
        assertEquals(List.of("verify", "a b"), p.checks().get(0).args());
        assertEquals(Duration.ofSeconds(600), p.checks().get(0).timeout());
    }

    @Test
    void planUnableCarriesReason() {
        AgentUnable e = assertThrows(AgentUnable.class, () -> Contracts.parsePlan(
                "{\"status\":\"unable\",\"message\":\"противоречие\",\"text\":\"\","
                        + "\"externalReviewRecommended\":false,\"checks\":[]}"));
        assertTrue(e.getMessage().contains("UNABLE") && e.getMessage().contains("противоречие"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}", "[]", "{\"status\":\"ready\"}",
        "{\"status\":\"maybe\",\"message\":\"\",\"text\":\"\",\"externalReviewRecommended\":false,\"checks\":[]}",
        "{\"status\":\"ready\",\"message\":\"\",\"text\":\"t\",\"externalReviewRecommended\":\"yes\",\"checks\":[]}",
        "{\"status\":\"ready\",\"message\":\"\",\"text\":\"t\",\"externalReviewRecommended\":false,\"checks\":"
                + "[{\"id\":\"a\",\"executable\":\"x\",\"args\":[1],\"timeoutSeconds\":5}]}",
        "{\"status\":\"ready\",\"message\":\"\",\"text\":\"t\",\"externalReviewRecommended\":false,\"checks\":"
                + "[{\"id\":\"a\",\"executable\":\"x\",\"args\":[],\"timeoutSeconds\":\"5\"}]}"})
    void malformedPlansAreRejected(String json) {
        assertThrows(JsonException.class, () -> Contracts.parsePlan(json));
    }

    @Test
    void executorStatuses() throws Exception {
        assertEquals(AgentOutcome.Kind.DONE, Contracts.parseExecutor("{\"status\":\"done\",\"message\":\"ok\"}").kind());
        assertEquals(AgentOutcome.Kind.QUESTION,
                Contracts.parseExecutor("{\"status\":\"question\",\"message\":\"?\"}").kind());
        assertEquals(AgentOutcome.Kind.UNABLE,
                Contracts.parseExecutor("{\"status\":\"unable\",\"message\":\"x\"}").kind());
        assertThrows(JsonException.class, () -> Contracts.parseExecutor("{\"status\":\"finished\",\"message\":\"\"}"));
        assertThrows(JsonException.class, () -> Contracts.parseExecutor("{\"status\":\"done\"}"));
    }

    @Test
    void reviewVerdictsAndFindings() throws Exception {
        Review r = Contracts.parseReview("{\"verdict\":\"CHANGES_REQUIRED\",\"conclusion\":\"правки\","
                + "\"findings\":[{\"text\":\"нет README\",\"blocking\":true}]}");
        assertEquals(Verdict.CHANGES_REQUIRED, r.verdict());
        assertTrue(r.findings().get(0).blocking());
        assertThrows(AgentUnable.class, () -> Contracts.parseReview(
                "{\"verdict\":\"UNABLE\",\"conclusion\":\"нет доступа\",\"findings\":[]}"));
        assertThrows(JsonException.class, () -> Contracts.parseReview(
                "{\"verdict\":\"MAYBE\",\"conclusion\":\"\",\"findings\":[]}"));
        assertThrows(JsonException.class, () -> Contracts.parseReview(
                "{\"verdict\":\"APPROVED\",\"conclusion\":\"ok\",\"findings\":[{\"text\":\"x\"}]}"));
    }

    @Test
    void claudeStructuredOutputIsExtractedFromObjectAndEventArray() throws Exception {
        String ok = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,"
                + "\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}";
        assertEquals(Map.of("status", "done", "message", "ok"), Json.object(Json.parse(
                Contracts.claudeStructuredOutput(ok))));
        String events = "[{\"type\":\"system\"}," + ok + "]";
        assertEquals("done", Json.object(Json.parse(Contracts.claudeStructuredOutput(events))).get("status"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "{\"type\":\"result\",\"subtype\":\"su",
        "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"structured_output\":{}}",
        "{\"type\":\"result\",\"subtype\":\"error_max_turns\",\"structured_output\":{}}",
        "{\"type\":\"result\",\"subtype\":\"success\",\"stop_reason\":\"max_tokens\",\"structured_output\":{}}",
        "{\"type\":\"result\",\"subtype\":\"success\",\"result\":\"текст без структуры\"}",
        "{\"type\":\"result\",\"subtype\":\"success\",\"structured_output\":\"строка\"}",
        "[{\"type\":\"system\"}]",
        "{\"type\":\"assistant\",\"subtype\":\"success\",\"is_error\":false,"
                + "\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}",
        "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":\"true\","
                + "\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}",
        "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":\"false\","
                + "\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}",
        "{\"type\":\"result\",\"subtype\":\"success\","
                + "\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}",
        "{\"type\":7,\"subtype\":\"success\",\"is_error\":false,"
                + "\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}",
        "{\"type\":\"unknown\",\"subtype\":\"success\",\"is_error\":\"true\","
                + "\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}"})
    void claudeTruncatedErroneousOrUnstructuredResponsesAreRejected(String stdout) {
        assertThrows(JsonException.class, () -> Contracts.claudeStructuredOutput(stdout));
    }

    @Test
    void windowsQuotingKeepsQuotesAndBackslashesOfJsonArguments() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        assertEquals("\"a\\\"b\"", AgentProcess.quoteForWindows("a\"b"));
        assertEquals("\"x\\\\\\\"y\"", AgentProcess.quoteForWindows("x\\\"y"));
        assertEquals("plain", AgentProcess.quoteForWindows("plain"));
    }

    @Test
    void hostEnvironmentTreatsMvnwAndPathsAsProjectFiles() {
        assertTrue(HostEnvironment.isProjectFile("mvnw.cmd"));
        assertTrue(HostEnvironment.isProjectFile("MVNW"));
        assertTrue(HostEnvironment.isProjectFile("gradlew.bat"));
        assertTrue(HostEnvironment.isProjectFile(".\\mvnw.cmd"));
        assertTrue(HostEnvironment.isProjectFile("scripts/run.sh"));
        assertFalse(HostEnvironment.isProjectFile("java"));
        assertFalse(HostEnvironment.isProjectFile("python"));
        assertFalse(HostEnvironment.isProjectFile("pytest.exe"));
    }

    @Test
    void cliConfigReadsPathsAndTimeoutFromEnvironment() {
        CliConfig c = CliConfig.fromEnvironment(Map.of("BATON_CODEX", "C:\\tools\\codex.cmd",
                "BATON_CLAUDE", "C:\\tools\\claude.exe", "BATON_CODEX_MODEL", "gpt-x",
                "BATON_CLAUDE_MODEL", " ", "BATON_CALL_TIMEOUT_MINUTES", "5", "PATH", ""), java.nio.file.Path.of("no-such-home"));
        assertEquals(List.of("C:\\tools\\codex.cmd"), c.codex());
        assertEquals(List.of("C:\\tools\\claude.exe"), c.claude());
        assertEquals(null, c.settings(), "файла настроек нет — настройки не заданы");
        assertEquals(Duration.ofMinutes(5), c.timeout());
        assertEquals(Duration.ofMinutes(30), CliConfig.fromEnvironment(Map.of("PATH", ""), java.nio.file.Path.of("no-such-home")).timeout());
    }

    // ---------- 2б, второй возврат: stop_reason и строгий structured_output ----------

    @ParameterizedTest
    @ValueSource(strings = {"7", "null", "true", "[\"end_turn\"]", "{\"a\":1}"})
    void stopReasonOfWrongTypeIsRejected(String stopReason) {
        String json = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"stop_reason\":" + stopReason
                + ",\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}";
        assertThrows(JsonException.class, () -> Contracts.claudeStructuredOutput(json));
    }

    @Test
    void stopReasonStringOrAbsentIsAccepted() throws Exception {
        String with = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"stop_reason\":\"end_turn\","
                + "\"structured_output\":{\"status\":\"done\",\"message\":\"ok\"}}";
        assertEquals("done", Json.object(Json.parse(Contracts.claudeStructuredOutput(with))).get("status"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"status\":\"done\",\"message\":\"ok\",\"extra\":1}",
        "{\"status\":\"done\",\"message\":\"ok\",\"files\":[]}",
        "{\"status\":\"done\"}",
        "{\"message\":\"ok\"}",
        "{\"status\":\"done\",\"message\":7}",
        "{\"status\":7,\"message\":\"ok\"}",
        "{\"status\":\"DONE\",\"message\":\"ok\"}"})
    void executorOutputMustMatchContractExactly(String structured) {
        assertThrows(JsonException.class, () -> Contracts.parseExecutor(structured));
    }

    @Test
    void savedLiveClaudeResponseIsStillAccepted() throws Exception {
        String saved;
        try (var in = ContractsTest.class.getResourceAsStream("claude-live-response.json")) {
            saved = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        AgentOutcome outcome = Contracts.parseExecutor(Contracts.claudeStructuredOutput(saved));
        assertEquals(AgentOutcome.Kind.DONE, outcome.kind());
        assertTrue(outcome.message().contains("Hello.java"), outcome.message());
    }
}
