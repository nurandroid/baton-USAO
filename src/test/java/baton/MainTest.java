package baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import baton.pipeline.BatonCli;
import baton.proc.RunLock;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    @TempDir
    Path tmp;

    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(buffer, true, StandardCharsets.UTF_8);

    String output() {
        return buffer.toString(StandardCharsets.UTF_8);
    }

    @Test
    void noArgumentsPrintsSingleLineBaton() {
        Main.run(new String[0], out);

        assertEquals("БАТОН" + System.lineSeparator(), output());
    }

    @Test
    void withArgumentsReportsUnavailableIntegrationsAndReleasesLock() throws Exception {
        Path spec = tmp.resolve("tz.md");
        Files.writeString(spec, "ТЗ");
        Path lock = tmp.resolve("run.lock");

        int code = Main.run(new String[] {spec.toString(), tmp.resolve("proto").toString()}, out, lock);

        assertEquals(1, code);
        assertTrue(output().contains("недоступн"));
        assertFalse(Files.exists(lock), "замок снят");
    }

    @Test
    void secondInstanceWithOtherFolderIsRejectedBeforeFirstExternalCall() throws Exception {
        Path spec = tmp.resolve("tz.md");
        Files.writeString(spec, "ТЗ");
        Path lock = tmp.resolve("run.lock");
        RunLock first = RunLock.acquire(lock, "первая папка");

        int code = Main.run(new String[] {spec.toString(), tmp.resolve("другая-папка").toString()}, out, lock);

        assertEquals(1, code);
        assertTrue(output().contains(lock.toString()));
        assertFalse(output().contains("недоступн"), "ни одна интеграция не вызывалась");
        assertFalse(Files.exists(tmp.resolve("другая-папка")));
        assertTrue(Files.exists(lock), "чужой замок не тронут");
        first.release();
    }

    @Test
    void lockFileCannotBeRedirectedWithSystemProperty() {
        String old = System.getProperty("baton.lock");
        System.setProperty("baton.lock", tmp.resolve("custom.lock").toString());
        try {
            Path expected = Path.of(System.getProperty("user.home"), ".baton", "run.lock");
            assertEquals(expected, BatonCli.defaultLockFile());
        } finally {
            if (old == null) {
                System.clearProperty("baton.lock");
            } else {
                System.setProperty("baton.lock", old);
            }
        }
    }
}
