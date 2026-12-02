package example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class DeliveryDateTest {

    private record Result(int code, String out, String err) {
    }

    private static Result run(String... args) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        int code = DeliveryDate.run(args, new PrintStream(o, true, StandardCharsets.UTF_8),
                new PrintStream(e, true, StandardCharsets.UTF_8));
        return new Result(code, o.toString(StandardCharsets.UTF_8), e.toString(StandardCharsets.UTF_8));
    }

    @Test
    void skipsWeekend() {
        Result r = run("2026-12-04", "2");
        assertEquals(0, r.code());
        assertEquals("2026-12-08" + System.lineSeparator(), r.out());
        assertEquals("", r.err());
    }

    @Test
    void weekendStartWithMultipleOfFive() {
        Result r = run("2026-12-05", "5");
        assertEquals(0, r.code());
        assertEquals("2026-12-11" + System.lineSeparator(), r.out());
        assertEquals("2026-12-11",
                DeliveryDate.add(java.time.LocalDate.of(2026, 12, 6), 5).toString());
    }

    @Test
    void zeroReturnsSameDate() {
        Result r = run("2026-12-05", "0");
        assertEquals(0, r.code());
        assertEquals("2026-12-05" + System.lineSeparator(), r.out());
    }

    @Test
    void invalidDate() {
        for (String d : new String[] {"2026-02-30", "2026-13-01", "2026-1-01", "abc"}) {
            Result r = run(d, "1");
            assertNotEquals(0, r.code(), d);
            assertEquals("", r.out());
            assertTrue(r.err().contains("Ошибка"), d);
        }
    }

    @Test
    void negativeDays() {
        Result r = run("2026-12-04", "-1");
        assertNotEquals(0, r.code());
        assertEquals("", r.out());
        assertTrue(r.err().contains("отрицательным"));
    }

    @Test
    void nonIntegerDays() {
        Result r = run("2026-12-04", "1.5");
        assertNotEquals(0, r.code());
        assertTrue(r.err().contains("целым"));
    }

    @Test
    void wrongArgumentCount() {
        for (String[] a : new String[][] {{}, {"2026-12-04"}, {"2026-12-04", "1", "2"}}) {
            Result r = run(a);
            assertNotEquals(0, r.code());
            assertEquals("", r.out());
            assertTrue(r.err().contains("2 аргумента"));
        }
    }
}
