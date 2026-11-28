package baton.pipeline;

import java.util.List;

/** Итог запуска: PASS либо остановка на этапе с причиной. */
public record RunResult(boolean pass, Stage stage, String reason, List<String> report) {

    public int exitCode() {
        return pass ? 0 : 1;
    }
}
