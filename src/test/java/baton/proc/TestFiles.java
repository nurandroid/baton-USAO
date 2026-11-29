package baton.proc;

import baton.tree.TreeCopy;
import java.nio.file.Files;
import java.nio.file.Path;

/** Удаление временных папок, которые Windows может ещё удерживать после остановки процессов. */
public final class TestFiles {

    private TestFiles() {
    }

    public static void deleteWithRetry(Path dir) {
        for (int i = 0; i < 75 && Files.exists(dir); i++) {
            TreeCopy.deleteRecursively(dir);
            if (!Files.exists(dir)) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
