package baton.proc;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

/** Принудительная остановка процессов и их потомков. Подтверждение остановки выполняет запускатель. */
@FunctionalInterface
public interface TreeKiller {

    void kill(Collection<ProcessHandle> handles);

    /** На Windows — {@code taskkill /T /F}; иначе — {@code destroyForcibly} для процесса и потомков. */
    static TreeKiller platform() {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return handles -> {
            for (ProcessHandle h : handles) {
                if (!h.isAlive()) {
                    continue; // PID уже мог быть выдан постороннему процессу
                }
                if (windows) {
                    taskkill(h.pid());
                } else {
                    h.descendants().forEach(ProcessHandle::destroyForcibly);
                    h.destroyForcibly();
                }
            }
        };
    }

    private static void taskkill(long pid) {
        try {
            Process p = new ProcessBuilder("taskkill", "/T", "/F", "/PID", Long.toString(pid))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!p.waitFor(15, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // отсутствие подтверждения выявит последующая проверка живых процессов
        }
    }
}
