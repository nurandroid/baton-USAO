package baton.proc;

import java.util.Collection;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Принудительная остановка процессов и их потомков. Подтверждение остановки выполняет запускатель. */
@FunctionalInterface
public interface TreeKiller {

    void kill(Collection<ProcessHandle> handles);

    /** На Windows — {@code taskkill /T /F}; иначе — {@code destroyForcibly} для процесса и потомков. */
    static TreeKiller platform() {
        return platform(null);
    }

    /** Необязательная диагностика результата штатного {@code taskkill}. */
    static TreeKiller platform(Consumer<String> diagnostics) {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return handles -> {
            for (ProcessHandle h : handles) {
                if (!h.isAlive()) {
                    continue; // PID уже мог быть выдан постороннему процессу
                }
                if (windows) {
                    taskkill(h.pid(), diagnostics);
                } else {
                    h.descendants().forEach(ProcessHandle::destroyForcibly);
                    h.destroyForcibly();
                }
            }
        };
    }

    private static void taskkill(long pid, Consumer<String> diagnostics) {
        Process task = null;
        String result;
        try {
            task = new ProcessBuilder("taskkill", "/T", "/F", "/PID", Long.toString(pid))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!task.waitFor(15, TimeUnit.SECONDS)) {
                task.destroyForcibly();
                result = "timeout";
            } else {
                result = diagnostics == null ? "" : "exit=" + task.exitValue();
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // отсутствие подтверждения выявит последующая проверка живых процессов
            result = "error=" + e.getClass().getSimpleName();
        }
        if (diagnostics != null) {
            try {
                String helper = task == null ? "?" : Long.toString(task.pid());
                diagnostics.accept("taskkill target=" + pid + " helper=" + helper + " " + result);
            } catch (RuntimeException ignored) {
                // Сбой диагностики не должен помешать остановке остальных процессов.
            }
        }
    }
}
