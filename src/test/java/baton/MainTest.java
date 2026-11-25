package baton;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
