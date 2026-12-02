package baton.tree;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.stream.Stream;

/** Копирование проверенного дерева (обычные файлы и каталоги, включая пустые). */
public final class TreeCopy {

    private TreeCopy() {
    }

    public static void copy(Path source, Path target) throws IOException {
        copy(source, source, target);
    }

    private static void copy(Path root, Path source, Path target) throws IOException {
        Files.createDirectories(target);
        try (Stream<Path> children = Files.list(source)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                Path dest = target.resolve(child.getFileName().toString());
                if (Files.isDirectory(child, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    if (TreeSnapshot.isGenerated(root.relativize(child).toString())) {
                        continue; // каталог сборки не переносится: проверка соберёт его заново
                    }
                    copy(root, child, dest);
                } else {
                    Files.copy(child, dest, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }

    /** Рекурсивное удаление; ошибки отдельных элементов не прерывают обход. */
    public static boolean deleteRecursively(Path root) {
        boolean ok = true;
        if (Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> children = Files.list(root)) {
                for (Path child : (Iterable<Path>) children::iterator) {
                    ok &= deleteRecursively(child);
                }
            } catch (IOException e) {
                ok = false;
            }
        }
        try {
            Files.deleteIfExists(root);
        } catch (IOException e) {
            ok = false;
        }
        return ok;
    }
}
