package baton.pipeline;

import baton.pipeline.Integrations.CheckResult;
import java.io.IOException;
import java.nio.file.Path;

/** Журнал проверок текущего прогона: запись результата сразу после каждой команды. */
@FunctionalInterface
public interface CheckJournal {

    /** Дописывает результат; сбой записи прерывает проверки технической остановкой. */
    void append(Path prototype, int cycle, CheckResult result) throws IOException;
}
