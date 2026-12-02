package baton.proc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Журнал вызовов внешних CLI одного прогона. Каждый вызов получает номер и временные файлы полного захвата
 * stdout и stderr. Сохраняются только вызовы, помеченные сбоем ({@link Call#fail}); остальные временные файлы
 * удаляются при завершении прогона. Штатные ответы ролей (валидный UNABLE, блокирующее ревью) сбоем не являются.
 */
public class CallLog {

    private final Path base;
    private Path spill;
    private int counter;
    private final List<Call> calls = new ArrayList<>();

    /** @param base папка для временных файлов захвата (обычно временная папка системы) */
    public CallLog(Path base) {
        this.base = base;
    }

    /** Журнал без захвата: вызовы выполняются как раньше. */
    public static CallLog none() {
        return new CallLog(null) {
            @Override
            public synchronized Call begin(String stage, String role) {
                return new Call(0, stage, role, null);
            }
        };
    }

    /** Начинает вызов. Если файлы захвата создать не удалось, вызов идёт без захвата (capture() == null). */
    public synchronized Call begin(String stage, String role) {
        counter++;
        OutputCapture capture = null;
        try {
            if (spill == null) {
                spill = Files.createTempDirectory(base, "baton-cli-");
            }
            String prefix = String.format("call-%02d-", counter);
            capture = new OutputCapture(Files.createFile(spill.resolve(prefix + "stdout.bin")),
                    Files.createFile(spill.resolve(prefix + "stderr.bin")));
        } catch (IOException | RuntimeException e) {
            capture = null;
        }
        Call call = new Call(counter, stage, role, capture);
        calls.add(call);
        return call;
    }

    /** Вызовы, помеченные сбоем, в порядке номеров. */
    public synchronized List<Call> failed() {
        return calls.stream().filter(c -> c.reason() != null).toList();
    }

    /** Удаляет временные файлы, кроме перечисленных вызовов (их файлы остаются единственной копией). */
    public synchronized void cleanup(List<Call> keep) {
        if (spill == null) {
            return;
        }
        boolean kept = false;
        for (Call c : calls) {
            if (c.capture() == null) {
                continue;
            }
            if (keep.contains(c)) {
                kept = true;
                continue;
            }
            for (Path f : List.of(c.capture().stdoutFile(), c.capture().stderrFile())) {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException | RuntimeException ignored) {
                    // временный файл остаётся в системной папке
                }
            }
        }
        if (!kept) {
            try {
                Files.deleteIfExists(spill);
            } catch (IOException | RuntimeException ignored) {
                // папка не пуста или занята
            }
        }
    }

    /** Один вызов внешнего CLI. */
    public static final class Call {
        private final int number;
        private final String stage;
        private final String role;
        private final OutputCapture capture;
        private volatile String reason;

        Call(int number, String stage, String role, OutputCapture capture) {
            this.number = number;
            this.stage = stage;
            this.role = role;
            this.capture = capture;
        }

        public int number() {
            return number;
        }

        /** Этап конвейера (CLI, PLAN, EXECUTE, FIX, REVIEW). */
        public String stage() {
            return stage;
        }

        /** Роль вызова: проверка версии, архитектор, исполнитель, ревьюер и т. п. */
        public String role() {
            return role;
        }

        public OutputCapture capture() {
            return capture;
        }

        /** Причина сбоя или null. Первая причина сохраняется. */
        public String reason() {
            return reason;
        }

        public void fail(String why) {
            if (reason == null) {
                reason = why == null ? "сбой" : why;
            }
        }
    }
}
