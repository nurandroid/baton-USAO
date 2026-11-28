package baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class MainTest {

    @Test
    void noArgumentsPrintsSingleLineBaton() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buffer, true, StandardCharsets.UTF_8);

        Main.run(new String[0], out);

        assertEquals("БАТОН" + System.lineSeparator(), buffer.toString(StandardCharsets.UTF_8));
    }

    @Test
    void withArgumentsReportsUnavailableIntegrations() throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buffer, true, StandardCharsets.UTF_8);
        java.nio.file.Path spec = java.nio.file.Files.createTempFile("tz", ".md");
        java.nio.file.Files.writeString(spec, "ТЗ");

        int code = Main.run(new String[] {spec.toString(), spec + "-dir"}, out);

        assertEquals(1, code);
        assertTrue(buffer.toString(StandardCharsets.UTF_8).contains("недоступн"));
        java.nio.file.Files.delete(spec);
    }
}
