package baton.pipeline;

import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;

/** Терминальный обработчик: разбирает аргументы и запускает конвейер. */
public final class BatonCli {

    private BatonCli() {
    }

    /** Единственный общий файл-замок: {@code ~/.baton/run.lock}. Переопределить его при обычном запуске нельзя. */
    public static Path defaultLockFile() {
        return Path.of(System.getProperty("user.home"), ".baton", "run.lock");
    }

    public static int run(String[] args, InputStream in, PrintStream out, Integrations integrations) {
        return run(args, in, out, integrations, defaultLockFile());
    }

    /** @return 0 — PASS, 1 — остановка, 2 — неверные аргументы. */
    public static int run(String[] args, InputStream in, PrintStream out, Integrations integrations,
                          Path lockFile) {
        return run(args, in, out, integrations, lockFile, new baton.proc.CancelToken());
    }

    public static int run(String[] args, InputStream in, PrintStream out, Integrations integrations,
                          Path lockFile, baton.proc.CancelToken cancel) {
        if (args.length != 2) {
            out.println("Использование: baton <файл-ТЗ> <новая-или-пустая-папка>");
            return 2;
        }
        Path spec;
        Path dir;
        try {
            spec = Path.of(args[0]);
            dir = Path.of(args[1]);
        } catch (java.nio.file.InvalidPathException e) {
            out.println("Недопустимый путь: " + e.getInput());
            return 2;
        }
        return new Pipeline(integrations, in, out, lockFile, cancel).run(spec, dir).exitCode();
    }
}
