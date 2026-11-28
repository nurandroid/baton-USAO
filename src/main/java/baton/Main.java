package baton;

import baton.pipeline.BatonCli;
import baton.pipeline.CommandChecks;
import baton.pipeline.DiskEvidenceStore;
import baton.pipeline.Integrations;
import baton.pipeline.TreeFingerprint;
import baton.proc.CancelToken;
import baton.proc.ProcessRunner;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;

public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        int code = run(args, System.out);
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(String[] args, PrintStream out) {
        return run(args, out, BatonCli.defaultLockFile());
    }

    static int run(String[] args, PrintStream out, Path lockFile) {
        if (args.length == 0) {
            out.println("БАТОН");
            return 0;
        }
        // Агентские интеграции (архитектор, окружение, исполнитель, ревьюер) подключаются в задаче 2б.
        Integrations base = Integrations.unavailable();
        DiskEvidenceStore evidence = new DiskEvidenceStore(Clock.systemUTC());
        Integrations wired = new Integrations(
                base.architect(),
                base.environment(),
                base.executor(),
                new CommandChecks(new ProcessRunner(), Path.of(System.getProperty("java.io.tmpdir")),
                        new CancelToken(), evidence),
                base.reviewer(),
                new TreeFingerprint(),
                evidence);
        return BatonCli.run(args, System.in, out, wired, lockFile);
    }
}
