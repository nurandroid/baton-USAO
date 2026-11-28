package baton.proc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * Общий файл-замок: один активный запуск BATON независимо от целевой папки.
 * Снимается только после подтверждённого завершения внешней работы.
 */
public final class RunLock {

    private final Path file;
    private boolean unconfirmed;

    private RunLock(Path file) {
        this.file = file;
    }

    /** Атомарно занимает замок; если файл уже есть, бросает {@link Held}. */
    public static RunLock acquire(Path file, String info) throws Held, IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            Files.writeString(file, "pid=" + ProcessHandle.current().pid() + "\nstarted=" + Instant.now()
                    + "\ntarget=" + info + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException e) {
            throw new Held(file);
        }
        return new RunLock(file);
    }

    public Path path() {
        return file;
    }

    /** Остановка внешней работы не подтверждена: замок останется на диске. */
    public void markUnconfirmed() {
        unconfirmed = true;
    }

    public boolean isUnconfirmed() {
        return unconfirmed;
    }

    /** @return true, если файл снят; false, если оставлен из-за неподтверждённой остановки. */
    public boolean release() {
        if (unconfirmed) {
            return false;
        }
        try {
            Files.deleteIfExists(file);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public static final class Held extends Exception {
        private final Path path;

        public Held(Path path) {
            super("замок занят: " + path
                    + ". Если предыдущий запуск завершился с неподтверждённой остановкой, удалите файл вручную"
                    + " только после проверки, что внешних процессов этого прогона, включая дочерние, больше нет");
            this.path = path;
        }

        public Path path() {
            return path;
        }
    }
}
