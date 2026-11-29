package baton.agent;

import baton.pipeline.Integrations.Cancelled;
import baton.pipeline.Integrations.UnconfirmedTermination;
import baton.proc.CancelToken;
import baton.proc.ProcessRequest;
import baton.proc.ProcessResult;
import baton.proc.ProcessRunner;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Запуск внешнего CLI через общий запускатель. Нарушение инварианта (неподтверждённая остановка дерева)
 * имеет приоритет над любым ответом процесса, в том числе корректным.
 */
final class AgentProcess {

    private static final int DETAIL_LIMIT = 600;

    private final ProcessRunner runner;
    private final CancelToken cancel;

    AgentProcess(ProcessRunner runner, CancelToken cancel) {
        this.runner = runner;
        this.cancel = cancel;
    }

    /** Возвращает результат только для подтверждённого завершения с кодом 0. */
    ProcessResult run(List<String> prefix, List<String> args, Path cwd, String stdin, Duration timeout, String what)
            throws UnconfirmedTermination, Cancelled, AgentFailure {
        List<String> all = new ArrayList<>(prefix.subList(1, prefix.size()));
        for (String a : args) {
            all.add(quoteForWindows(a));
        }
        ProcessResult r = runner.run(new ProcessRequest(prefix.get(0), all, cwd, stdin, timeout), cancel);
        if (!r.terminationConfirmed()) {
            throw new UnconfirmedTermination(what + ": " + r.detail());
        }
        switch (r.outcome()) {
            case CANCELLED:
                throw new Cancelled();
            case TIMED_OUT:
                throw new AgentFailure(what + ": таймаут " + timeout.toMinutes() + " мин");
            case START_FAILED:
            case ERROR:
                throw new AgentFailure(what + ": " + r.detail());
            default:
                break;
        }
        if (r.exitCode() != 0) {
            if (SubscriptionLimit.matches(r.stderr(), r.stdout())) {
                throw new SubscriptionLimit(what, tail(r.stderr(), r.stdout()));
            }
            throw new AgentFailure(what + ": код выхода " + r.exitCode() + "; " + tail(r.stderr(), r.stdout()));
        }
        return r;
    }

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");

    /**
     * Java на Windows не экранирует двойные кавычки внутри аргумента: JSON-схема дошла бы до CLI без кавычек.
     * Аргумент с кавычкой заключается в кавычки по правилам разбора командной строки MSVCRT.
     */
    static String quoteForWindows(String arg) {
        if (!WINDOWS || arg.indexOf('"') < 0) {
            return arg;
        }
        StringBuilder sb = new StringBuilder("\"");
        int backslashes = 0;
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                sb.append("\\".repeat(backslashes * 2 + 1)).append('"');
            } else {
                sb.append("\\".repeat(backslashes)).append(c);
            }
            backslashes = 0;
        }
        sb.append("\\".repeat(backslashes * 2)).append('"');
        return sb.toString();
    }

    static String tail(String... texts) {
        String all = String.join(" ", texts).strip().replaceAll("\\s+", " ");
        return all.length() <= DETAIL_LIMIT ? all : "…" + all.substring(all.length() - DETAIL_LIMIT);
    }
}
