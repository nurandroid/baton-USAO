package baton.agent;

import baton.pipeline.Integrations.AgentOutcome;
import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.Finding;
import baton.pipeline.Integrations.Plan;
import baton.pipeline.Integrations.Review;
import baton.pipeline.Integrations.Verdict;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** JSON-контракты ролей: схемы ответов и строгий разбор. Любое отклонение формы — технический сбой. */
final class Contracts {

    static final String PLAN_SCHEMA = """
            {"type":"object","additionalProperties":false,
             "required":["status","message","text","externalReviewRecommended","checks"],
             "properties":{
              "status":{"type":"string","enum":["ready","unable"]},
              "message":{"type":"string"},
              "text":{"type":"string"},
              "externalReviewRecommended":{"type":"boolean"},
              "checks":{"type":"array","items":{"type":"object","additionalProperties":false,
               "required":["id","executable","args","timeoutSeconds"],
               "properties":{"id":{"type":"string"},"executable":{"type":"string"},
                "args":{"type":"array","items":{"type":"string"}},
                "timeoutSeconds":{"type":"integer"}}}}}}
            """.replaceAll("\\s*\\n\\s*", "");

    static final String EXECUTOR_SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["status","message"],
             "properties":{"status":{"type":"string","enum":["done","question","unable"]},
              "message":{"type":"string"}}}
            """.replaceAll("\\s*\\n\\s*", "");

    static final String REVIEW_SCHEMA = """
            {"type":"object","additionalProperties":false,"required":["verdict","conclusion","findings"],
             "properties":{"verdict":{"type":"string","enum":["APPROVED","CHANGES_REQUIRED","UNABLE"]},
              "conclusion":{"type":"string"},
              "findings":{"type":"array","items":{"type":"object","additionalProperties":false,
               "required":["text","blocking"],
               "properties":{"text":{"type":"string"},"blocking":{"type":"boolean"}}}}}}
            """.replaceAll("\\s*\\n\\s*", "");

    private Contracts() {
    }

    static Plan parsePlan(String json) throws JsonException, AgentUnable {
        Map<String, Object> o = Json.object(Json.parse(json));
        String status = Json.string(o, "status");
        if (status.equals("unable")) {
            throw new AgentUnable("архитектор", Json.string(o, "message"));
        }
        if (!status.equals("ready")) {
            throw new JsonException("неизвестный статус плана: " + status);
        }
        List<CheckCommand> checks = new ArrayList<>();
        for (Object item : Json.array(o.get("checks"))) {
            Map<String, Object> c = Json.object(item);
            List<String> args = new ArrayList<>();
            for (Object a : Json.array(c.get("args"))) {
                if (!(a instanceof String str)) {
                    throw new JsonException("аргумент команды не строка");
                }
                args.add(str);
            }
            checks.add(new CheckCommand(Json.string(c, "id"), Json.string(c, "executable"), args,
                    Duration.ofSeconds(Json.integer(c, "timeoutSeconds"))));
        }
        return new Plan(Json.string(o, "text"), Json.bool(o, "externalReviewRecommended"), checks);
    }

    static AgentOutcome parseExecutor(String json) throws JsonException {
        Map<String, Object> o = Json.object(Json.parse(json));
        if (!o.keySet().equals(java.util.Set.of("status", "message"))) {
            throw new JsonException("ответ исполнителя не соответствует контракту: поля " + o.keySet());
        }
        String message = Json.string(o, "message");
        return switch (Json.string(o, "status")) {
            case "done" -> new AgentOutcome(AgentOutcome.Kind.DONE, message);
            case "question" -> new AgentOutcome(AgentOutcome.Kind.QUESTION, message);
            case "unable" -> new AgentOutcome(AgentOutcome.Kind.UNABLE, message);
            default -> throw new JsonException("неизвестный статус исполнителя");
        };
    }

    static Review parseReview(String json) throws JsonException, AgentUnable {
        Map<String, Object> o = Json.object(Json.parse(json));
        String verdict = Json.string(o, "verdict");
        String conclusion = Json.string(o, "conclusion");
        if (verdict.equals("UNABLE")) {
            throw new AgentUnable("ревьюер", conclusion);
        }
        Verdict v;
        try {
            v = Verdict.valueOf(verdict);
        } catch (IllegalArgumentException e) {
            throw new JsonException("неизвестный вердикт: " + verdict);
        }
        List<Finding> findings = new ArrayList<>();
        for (Object item : Json.array(o.get("findings"))) {
            Map<String, Object> f = Json.object(item);
            findings.add(new Finding(Json.string(f, "text"), Json.bool(f, "blocking")));
        }
        return new Review(v, conclusion, findings);
    }

    /**
     * Ответ Claude Code {@code --output-format json}: возвращает {@code structured_output} как JSON-текст.
     * Усечённый, ошибочный или без структурированного вывода ответ отклоняется даже при коде выхода 0.
     */
    static String claudeStructuredOutput(String stdout) throws JsonException {
        Object parsed = Json.parse(stdout.strip());
        Map<String, Object> result;
        if (parsed instanceof List<?> events) {
            result = null;
            for (Object e : events) {
                if (e instanceof Map<?, ?> m && "result".equals(m.get("type"))) {
                    result = Json.object(m);
                }
            }
            if (result == null) {
                throw new JsonException("в ответе Claude нет итогового события");
            }
        } else {
            result = Json.object(parsed);
        }
        if (!"result".equals(result.get("type"))) {
            throw new JsonException("неизвестный тип ответа Claude: " + result.get("type"));
        }
        if (!(result.get("is_error") instanceof Boolean isError)) {
            throw new JsonException("поле is_error отсутствует или не логическое");
        }
        if (isError) {
            throw new JsonException("Claude сообщил об ошибке: " + result.get("subtype"));
        }
        Object subtype = result.get("subtype");
        if (subtype != null && !"success".equals(subtype)) {
            throw new JsonException("Claude завершился со статусом " + subtype);
        }
        if (result.containsKey("stop_reason") && !(result.get("stop_reason") instanceof String)) {
            throw new JsonException("поле stop_reason имеет неверный тип");
        }
        if ("max_tokens".equals(result.get("stop_reason"))) {
            throw new JsonException("ответ Claude усечён по лимиту токенов");
        }
        Object structured = result.get("structured_output");
        if (!(structured instanceof Map<?, ?>)) {
            throw new JsonException("в ответе Claude нет structured_output");
        }
        return Json.write(structured);
    }
}
