package baton.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConsoleCopyTest {

    @TempDir
    Path tmp;

    static final Charset CP866 = Charset.forName("IBM866");

    @Test
    void consoleGetsItsOwnEncodingAndFileGetsLosslessUtf8EvenWhenWrittenInPiecesAndBeforeAttach() throws Exception {
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        ConsoleCopy copy = new ConsoleCopy(console, CP866);
        byte[] bytes = "Привет — мир\n".getBytes(StandardCharsets.UTF_8); // «—» нет в IBM866
        copy.write(bytes, 0, 5);
        copy.attach(tmp.resolve("console.txt")); // накопленное записывается первым
        copy.write(bytes, 5, bytes.length - 5);
        copy.write("Второй\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("Привет ? мир\nВторой\n", console.toString(CP866), "консоль: символ вне кодировки заменён");
        assertEquals("Привет — мир\nВторой\n", Files.readString(tmp.resolve("console.txt"), StandardCharsets.UTF_8),
                "файл без потерь");
        assertNull(copy.error());
    }

    @Test
    void multiByteCharacterSplitBetweenWritesIsDecodedCorrectly() throws Exception {
        ConsoleCopy copy = new ConsoleCopy(new ByteArrayOutputStream(), StandardCharsets.UTF_8);
        copy.attach(tmp.resolve("c.txt"));
        byte[] b = "Ж".getBytes(StandardCharsets.UTF_8);
        copy.write(b, 0, 1);
        copy.write(b, 1, 1);
        assertEquals("Ж", Files.readString(tmp.resolve("c.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void failureToWriteCopyDoesNotAffectConsole() throws Exception {
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        ConsoleCopy copy = new ConsoleCopy(console, StandardCharsets.UTF_8);
        copy.attach(tmp.resolve("нет-папки").resolve("console.txt"));
        copy.write("текст\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("текст\n", console.toString(StandardCharsets.UTF_8));
        assertNotNull(copy.error());
    }
}
