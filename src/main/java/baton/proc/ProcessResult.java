package baton.proc;

import java.util.List;

/**
 * Итог запуска. {@code terminationConfirmed} истинно, только если подтверждено отсутствие
 * живых процессов всего дерева; {@code survivors} — идентификаторы оставшихся.
 */
public record ProcessResult(
        Outcome outcome,
        int exitCode,
        String stdout,
        String stderr,
        boolean terminationConfirmed,
        List<Long> survivors,
        String detail) {

    public enum Outcome { EXITED, TIMED_OUT, CANCELLED, START_FAILED, ERROR }
}
