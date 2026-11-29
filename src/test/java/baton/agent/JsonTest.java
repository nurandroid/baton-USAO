package baton.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JsonTest {

    @Test
    void parsesObjectsArraysAndScalars() throws Exception {
        Object v = Json.parse("{\"a\":1,\"b\":[true,false,null,\"x\"],\"c\":{\"d\":-2.5e1},\"e\":\"\"}");
        Map<String, Object> o = Json.object(v);
        assertEquals(1L, o.get("a"));
        assertEquals(List.of(true, false, "x").size() + 1, Json.array(o.get("b")).size());
        assertEquals(-25.0, Json.object(o.get("c")).get("d"));
        assertEquals("", o.get("e"));
    }

    @Test
    void decodesEscapesUnicodeAndSurrogatePairs() throws Exception {
        Object v = Json.parse("\"\\u041f\\u0440\\u0438\\u0432\\u0435\\u0442 \\\"q\\\" \\\\ \\n\\t \\ud83d\\ude00 Привет\"");
        assertEquals("Привет \"q\" \\ \n\t \uD83D\uDE00 Привет", v);
    }

    @Test
    void writesAndQuotesRoundTrip() throws Exception {
        String text = "строка \"в кавычках\"\n\\ \u0001 \uD83D\uDE00";
        assertEquals(text, Json.parse(Json.quote(text)));
        Object back = Json.parse(Json.write(Map.of("k", List.of(1L, "я", true))));
        assertEquals(List.of(1L, "я", true), Json.object(back).get("k"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "{", "{\"a\":", "{\"a\":1", "[1,2", "{\"a\":1} x", "{'a':1}", "{\"a\":1,}",
        "[1,]", "\"abc", "\"\\q\"", "\"\\u12\"", "tru", "01", "{\"a\" 1}", "nul", "{\"a\":1}{\"b\":2}", "\"\n\""})
    void rejectsMalformedOrTruncatedDocuments(String bad) {
        assertThrows(JsonException.class, () -> Json.parse(bad));
    }

    @Test
    void rejectsExcessiveNesting() {
        String deep = "[".repeat(500) + "]".repeat(500);
        assertThrows(JsonException.class, () -> Json.parse(deep));
    }

    @Test
    void typedAccessorsRejectWrongTypes() throws Exception {
        Map<String, Object> o = Json.object(Json.parse("{\"s\":\"x\",\"n\":3,\"b\":true,\"arr\":[1]}"));
        assertEquals("x", Json.string(o, "s"));
        assertEquals(3L, Json.integer(o, "n"));
        assertTrue(Json.bool(o, "b"));
        assertThrows(JsonException.class, () -> Json.string(o, "n"));
        assertThrows(JsonException.class, () -> Json.string(o, "missing"));
        assertThrows(JsonException.class, () -> Json.bool(o, "s"));
        assertThrows(JsonException.class, () -> Json.integer(o, "s"));
        assertThrows(JsonException.class, () -> Json.object(o.get("arr")));
        assertThrows(JsonException.class, () -> Json.array(o.get("s")));
    }
}
