package baton.tree;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TreeCopyTest {

    @TempDir
    Path tmp;

    @Test
    void removesOrdinaryTree() throws Exception {
        Path copy = tmp.resolve("copy");
        Path dir = Files.createDirectories(copy.resolve("nested"));
        Files.writeString(dir.resolve("file.txt"), "copy");

        assertTrue(TreeCopy.deleteRecursively(copy));
        assertFalse(Files.exists(copy));
    }

    @Test
    void removesSymbolicLinkWithoutTouchingItsTarget() throws Exception {
        Path copy = Files.createDirectory(tmp.resolve("copy"));
        Path target = Files.createDirectory(tmp.resolve("outside-copy"));
        Path marker = Files.writeString(target.resolve("keep.txt"), "original");
        Path link = copy.resolve("symlink");
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "символическая ссылка недоступна: " + e.getMessage());
        }

        try {
            assertTrue(TreeCopy.deleteRecursively(copy));
            assertFalse(Files.exists(copy, LinkOption.NOFOLLOW_LINKS));
            assertEquals("original", Files.readString(marker));
        } finally {
            Files.deleteIfExists(link);
        }
    }

    @EnabledOnOs(OS.WINDOWS)
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removesJunctionWithoutTouchingItsTarget(boolean atRoot) throws Exception {
        Path copy = tmp.resolve("copy");
        Path target = Files.createDirectory(tmp.resolve("outside-copy"));
        Path marker = Files.writeString(target.resolve("keep.txt"), "original");
        Path junction = atRoot ? copy : Files.createDirectory(copy).resolve("junction");
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), target.toString())
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), Charset.defaultCharset());
        assumeTrue(process.waitFor() == 0, "junction не создана: " + output);

        try {
            assertTrue(TreeCopy.deleteRecursively(copy));
            assertFalse(Files.exists(junction, LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(copy, LinkOption.NOFOLLOW_LINKS));
            assertTrue(Files.isDirectory(target));
            assertTrue(Files.exists(marker), "контрольный файл в каталоге назначения удалён");
            assertEquals("original", Files.readString(marker));
        } finally {
            Files.deleteIfExists(junction);
        }
    }
}
