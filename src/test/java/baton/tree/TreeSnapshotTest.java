package baton.tree;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TreeSnapshotTest {

    @TempDir
    Path tmp;

    Path tree(String name) throws IOException {
        return Files.createDirectories(tmp.resolve(name));
    }

    static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    String fp(Path root) throws Exception {
        return TreeSnapshot.of(root).fingerprint();
    }

    @Test
    void identicalTreesInDifferentPlacesHaveSameSha256() throws Exception {
        Path a = tree("a");
        Path b = tree("b");
        write(a.resolve("src/Main.java"), "class A {}");
        write(b.resolve("src/Main.java"), "class A {}");
        assertEquals(fp(a), fp(b));
        assertEquals(64, fp(a).length());
        assertTrue(fp(a).matches("[0-9a-f]{64}"));
    }

    @Test
    void contentPathTypeAndEmptyDirectoriesChangeFingerprint() throws Exception {
        Path a = tree("a");
        write(a.resolve("f.txt"), "один");
        String base = fp(a);

        write(a.resolve("f.txt"), "два");
        assertNotEquals(base, fp(a));
        write(a.resolve("f.txt"), "один");
        assertEquals(base, fp(a));

        Files.createDirectories(a.resolve("пусто"));
        String withEmpty = fp(a);
        assertNotEquals(base, withEmpty);

        Files.move(a.resolve("f.txt"), a.resolve("g.txt"));
        assertNotEquals(withEmpty, fp(a));
    }

    @Test
    void fileAndDirectoryWithSameNameAreDistinct() throws Exception {
        Path a = tree("a");
        Path b = tree("b");
        Files.writeString(a.resolve("x"), "");
        Files.createDirectories(b.resolve("x"));
        assertNotEquals(fp(a), fp(b));
    }

    @Test
    void pathAndContentBoundariesAreUnambiguous() throws Exception {
        Path a = tree("a");
        Path b = tree("b");
        Files.writeString(a.resolve("a"), "xb");
        Files.writeString(b.resolve("ab"), "x");
        assertNotEquals(fp(a), fp(b));
    }

    @Test
    void symbolicLinkIsRejectedWithPath() throws Exception {
        Path a = tree("a");
        Path target = tree("t");
        Path link = a.resolve("link");
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            assumeTrue(false, "символические ссылки недоступны: " + e);
        }
        TreeException e = assertThrows(TreeException.class, () -> TreeSnapshot.of(a));
        assertTrue(e.getMessage().contains(link.toString()), e.getMessage());
    }

    @Test
    void windowsJunctionIsRejectedWithPath() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path a = tree("a");
        Path target = tree("t");
        Path junction = a.resolve("junc");
        Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), target.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assumeTrue(p.waitFor() == 0, "junction не создана");
        try {
            TreeException e = assertThrows(TreeException.class, () -> TreeSnapshot.of(a));
            assertTrue(e.getMessage().contains(junction.toString()), e.getMessage());
        } finally {
            Files.delete(junction);
        }
    }

    @Test
    void unreadableElementIsRejectedWithPath() throws Exception {
        Path a = tree("a");
        write(a.resolve("секрет.txt"), "x");
        TreeException e = assertThrows(TreeException.class, () -> TreeSnapshot.of(a, path -> {
            throw new AccessDeniedException(path.toString());
        }));
        assertTrue(e.getMessage().contains("секрет.txt"), e.getMessage());
    }

    @Test
    void missingRootIsRejected() {
        assertThrows(TreeException.class, () -> TreeSnapshot.of(tmp.resolve("нет")));
    }

    @Test
    void copyIsIdenticalAndKeepsEmptyDirectories() throws Exception {
        Path a = tree("a");
        write(a.resolve("src/Main.java"), "class A {}");
        Files.createDirectories(a.resolve("empty/inner"));
        Path copy = tmp.resolve("copy");
        TreeSnapshot original = TreeSnapshot.of(a);
        TreeCopy.copy(a, copy);
        assertEquals(original.fingerprint(), TreeSnapshot.of(copy).fingerprint());
        assertTrue(Files.isDirectory(copy.resolve("empty/inner")));
    }

    @Test
    void intactCopyWithNewBuildFilesPasses() throws Exception {
        Path a = tree("a");
        write(a.resolve("src/Main.java"), "class A {}");
        Files.createDirectories(a.resolve("empty"));
        TreeSnapshot original = TreeSnapshot.of(a);
        Path copy = tmp.resolve("copy");
        TreeCopy.copy(a, copy);
        write(copy.resolve("target/classes/A.class"), "байткод");
        assertEquals(Optional.empty(), original.firstViolationIn(copy));
    }

    @Test
    void modifiedDeletedAndReplacedOriginalElementsAreDetected() throws Exception {
        Path a = tree("a");
        write(a.resolve("src/Main.java"), "class A {}");
        write(a.resolve("keep.txt"), "k");
        Files.createDirectories(a.resolve("empty"));
        TreeSnapshot original = TreeSnapshot.of(a);

        Path c1 = tmp.resolve("c1");
        TreeCopy.copy(a, c1);
        write(c1.resolve("src/Main.java"), "class B {}");
        assertTrue(original.firstViolationIn(c1).orElseThrow().contains("Main.java"));

        Path c2 = tmp.resolve("c2");
        TreeCopy.copy(a, c2);
        Files.delete(c2.resolve("keep.txt"));
        assertTrue(original.firstViolationIn(c2).orElseThrow().contains("keep.txt"));

        Path c3 = tmp.resolve("c3");
        TreeCopy.copy(a, c3);
        Files.delete(c3.resolve("empty"));
        assertTrue(original.firstViolationIn(c3).orElseThrow().contains("empty"));

        Path c4 = tmp.resolve("c4");
        TreeCopy.copy(a, c4);
        Files.delete(c4.resolve("empty"));
        Files.writeString(c4.resolve("empty"), "теперь файл");
        assertTrue(original.firstViolationIn(c4).orElseThrow().contains("empty"));
        assertFalse(original.firstViolationIn(a).isPresent());
    }

    // ---------- замечание 5: корень копии ----------

    @Test
    void deletedRootOfEmptyCopyIsDetectedWithPath() throws Exception {
        Path empty = tree("empty-original");
        TreeSnapshot snapshot = TreeSnapshot.of(empty);
        Path copy = tree("empty-copy");
        assertEquals(Optional.empty(), snapshot.firstViolationIn(copy));
        Files.delete(copy);
        String violation = snapshot.firstViolationIn(copy).orElseThrow();
        assertTrue(violation.contains(copy.toString()), violation);
    }

    @Test
    void rootReplacedByFileIsDetectedWithPath() throws Exception {
        TreeSnapshot snapshot = TreeSnapshot.of(tree("orig"));
        Path copy = tree("copy");
        Files.delete(copy);
        Files.writeString(copy, "файл вместо корня");
        assertTrue(snapshot.firstViolationIn(copy).orElseThrow().contains(copy.toString()));
    }

    @Test
    void rootReplacedByJunctionIsDetectedWithPath() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        TreeSnapshot snapshot = TreeSnapshot.of(tree("orig"));
        Path copy = tree("copy");
        Path elsewhere = tree("elsewhere");
        Files.delete(copy);
        Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", copy.toString(), elsewhere.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assumeTrue(p.waitFor() == 0, "junction не создана");
        try {
            String violation = snapshot.firstViolationIn(copy).orElseThrow();
            assertTrue(violation.contains(copy.toString()), violation);
        } finally {
            Files.delete(copy);
        }
    }

    @Test
    void junctionAsOriginalRootIsRejected() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path real = tree("real");
        Path junction = tmp.resolve("root-junction");
        Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), real.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assumeTrue(p.waitFor() == 0, "junction не создана");
        try {
            TreeException e = assertThrows(TreeException.class, () -> TreeSnapshot.of(junction));
            assertTrue(e.getMessage().contains(junction.toString()), e.getMessage());
        } finally {
            Files.delete(junction);
        }
    }

    @Test
    void buildOutputDirectoriesAreNotPartOfSnapshotFingerprintOrCopy() throws Exception {
        Path a = tree("a");
        Path b = tree("b");
        write(a.resolve("src/Main.java"), "class A {}");
        write(b.resolve("src/Main.java"), "class A {}");
        Files.createDirectories(b.resolve("pkg"));
        write(a.resolve("target/app.jar"), "собрано");
        write(a.resolve("pkg/__pycache__/m.pyc"), "байты");
        write(a.resolve(".pytest_cache/v/x"), "кэш");
        assertEquals(fp(a), fp(b), "каталоги сборки не меняют отпечаток");
        Path copy = tmp.resolve("copy");
        TreeCopy.copy(a, copy);
        assertFalse(Files.exists(copy.resolve("target")) || Files.exists(copy.resolve("pkg/__pycache__"))
                || Files.exists(copy.resolve(".pytest_cache")));
        assertTrue(Files.exists(copy.resolve("pkg")) && Files.exists(copy.resolve("src/Main.java")));
        assertEquals(fp(a), fp(copy));
    }

    @Test
    void sourceDirectoryNamedTargetBelowRootIsStillTracked() throws Exception {
        Path a = tree("a");
        Path b = tree("b");
        write(a.resolve("src/target/Data.java"), "class D {}");
        write(b.resolve("src/target/Data.java"), "class E {}");
        assertNotEquals(fp(a), fp(b));
    }
}
