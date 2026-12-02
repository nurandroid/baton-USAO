package baton.proc;

import java.nio.file.Path;

/**
 * Полный захват потоков вызова в файлы с начала вызова, независимо от буфера разбора. Файлы получают сырые байты.
 * Ошибка записи не прерывает вызов: она запоминается, и поток считается неполным.
 */
public final class OutputCapture {

    private final Path stdoutFile;
    private final Path stderrFile;
    private volatile String stdoutError;
    private volatile String stderrError;

    public OutputCapture(Path stdoutFile, Path stderrFile) {
        this.stdoutFile = stdoutFile;
        this.stderrFile = stderrFile;
    }

    public Path stdoutFile() {
        return stdoutFile;
    }

    public Path stderrFile() {
        return stderrFile;
    }

    /** Причина неполной записи stdout или null. */
    public String stdoutError() {
        return stdoutError;
    }

    /** Причина неполной записи stderr или null. */
    public String stderrError() {
        return stderrError;
    }

    void stdoutFailed(String reason) {
        if (stdoutError == null) {
            stdoutError = reason;
        }
    }

    void stderrFailed(String reason) {
        if (stderrError == null) {
            stderrError = reason;
        }
    }
}
