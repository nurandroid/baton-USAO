package baton.agent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;

/**
 * Минимальный строгий JSON (RFC 8259) без внешних зависимостей. Объекты — {@code Map<String,Object>},
 * массивы — {@code List<Object>}, числа — {@code Long} или {@code Double}.
 */
public final class Json {

    private static final int MAX_DEPTH = 100;

    private final String s;
    private int pos;

    private Json(String s) {
        this.s = s;
    }

    public static Object parse(String text) throws JsonException {
        if (text == null) {
            throw new JsonException("пустой документ");
        }
        Json p = new Json(text);
        p.skip();
        if (p.pos >= text.length()) {
            throw new JsonException("пустой документ");
        }
        Object v = p.value(0);
        p.skip();
        if (p.pos != text.length()) {
            throw new JsonException("лишние данные после JSON в позиции " + p.pos);
        }
        return v;
    }

    // ---------- типизированный доступ ----------

    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(Object v) throws JsonException {
        if (v instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new JsonException("ожидался объект");
    }

    @SuppressWarnings("unchecked")
    public static List<Object> array(Object v) throws JsonException {
        if (v instanceof List<?> l) {
            return (List<Object>) l;
        }
        throw new JsonException("ожидался массив");
    }

    public static String string(Map<String, Object> o, String key) throws JsonException {
        if (o.get(key) instanceof String str) {
            return str;
        }
        throw new JsonException("поле «" + key + "» отсутствует или не строка");
    }

    public static boolean bool(Map<String, Object> o, String key) throws JsonException {
        if (o.get(key) instanceof Boolean b) {
            return b;
        }
        throw new JsonException("поле «" + key + "» отсутствует или не логическое");
    }

    public static long integer(Map<String, Object> o, String key) throws JsonException {
        if (o.get(key) instanceof Long n) {
            return n;
        }
        throw new JsonException("поле «" + key + "» отсутствует или не целое число");
    }

    // ---------- запись ----------

    public static String write(Object v) {
        StringBuilder sb = new StringBuilder();
        write(sb, v);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String str) {
            sb.append(quote(str));
        } else if (v instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(quote(String.valueOf(e.getKey()))).append(':');
                write(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object o : it) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                write(sb, o);
            }
            sb.append(']');
        } else {
            sb.append(v);
        }
    }

    public static String quote(String text) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    // ---------- разбор ----------

    private Object value(int depth) throws JsonException {
        if (depth > MAX_DEPTH) {
            throw new JsonException("слишком глубокая вложенность");
        }
        if (pos >= s.length()) {
            throw new JsonException("неожиданный конец документа");
        }
        char c = s.charAt(pos);
        switch (c) {
            case '{':
                return object(depth);
            case '[':
                return array(depth);
            case '"':
                return string();
            case 't':
                literal("true");
                return Boolean.TRUE;
            case 'f':
                literal("false");
                return Boolean.FALSE;
            case 'n':
                literal("null");
                return null;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return number();
                }
                throw new JsonException("неожиданный символ «" + c + "» в позиции " + pos);
        }
    }

    private Map<String, Object> object(int depth) throws JsonException {
        pos++;
        Map<String, Object> map = new LinkedHashMap<>();
        skip();
        if (peek() == '}') {
            pos++;
            return map;
        }
        while (true) {
            skip();
            if (peek() != '"') {
                throw new JsonException("ожидался ключ в позиции " + pos);
            }
            String key = string();
            skip();
            expect(':');
            skip();
            map.put(key, value(depth + 1));
            skip();
            char c = next();
            if (c == '}') {
                return map;
            }
            if (c != ',') {
                throw new JsonException("ожидалась «,» или «}» в позиции " + (pos - 1));
            }
        }
    }

    private List<Object> array(int depth) throws JsonException {
        pos++;
        List<Object> list = new ArrayList<>();
        skip();
        if (peek() == ']') {
            pos++;
            return list;
        }
        while (true) {
            skip();
            list.add(value(depth + 1));
            skip();
            char c = next();
            if (c == ']') {
                return list;
            }
            if (c != ',') {
                throw new JsonException("ожидалась «,» или «]» в позиции " + (pos - 1));
            }
        }
    }

    private String string() throws JsonException {
        pos++;
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (pos >= s.length()) {
                throw new JsonException("незакрытая строка");
            }
            char c = s.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            }
            if (c < 0x20) {
                throw new JsonException("управляющий символ внутри строки");
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (pos >= s.length()) {
                throw new JsonException("незавершённая escape-последовательность");
            }
            char e = s.charAt(pos++);
            switch (e) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (pos + 4 > s.length()) {
                        throw new JsonException("незавершённая \\u-последовательность");
                    }
                    try {
                        sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                    } catch (NumberFormatException ex) {
                        throw new JsonException("некорректная \\u-последовательность");
                    }
                    pos += 4;
                }
                default -> throw new JsonException("неизвестная escape-последовательность \\" + e);
            }
        }
    }

    private Object number() throws JsonException {
        int start = pos;
        if (peek() == '-') {
            pos++;
        }
        if (peek() == '0') {
            pos++;
            if (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                throw new JsonException("ведущий ноль в числе");
            }
        } else {
            digits();
        }
        boolean fractional = false;
        if (peek() == '.') {
            fractional = true;
            pos++;
            digits();
        }
        if (peek() == 'e' || peek() == 'E') {
            fractional = true;
            pos++;
            if (peek() == '+' || peek() == '-') {
                pos++;
            }
            digits();
        }
        String text = s.substring(start, pos);
        try {
            return fractional ? (Object) Double.parseDouble(text) : (Object) Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new JsonException("некорректное число: " + text);
        }
    }

    private void digits() throws JsonException {
        int start = pos;
        while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
            pos++;
        }
        if (pos == start) {
            throw new JsonException("ожидалась цифра в позиции " + pos);
        }
    }

    private void literal(String word) throws JsonException {
        if (!s.startsWith(word, pos)) {
            throw new JsonException("некорректный литерал в позиции " + pos);
        }
        pos += word.length();
    }

    private void skip() {
        while (pos < s.length()) {
            char c = s.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
            } else {
                break;
            }
        }
    }

    private char peek() {
        return pos < s.length() ? s.charAt(pos) : '\0';
    }

    private char next() throws JsonException {
        if (pos >= s.length()) {
            throw new JsonException("неожиданный конец документа");
        }
        return s.charAt(pos++);
    }

    private void expect(char c) throws JsonException {
        if (next() != c) {
            throw new JsonException("ожидался символ «" + c + "» в позиции " + (pos - 1));
        }
    }
}
