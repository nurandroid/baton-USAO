package baton;

import baton.pipeline.BatonCli;
import baton.pipeline.Integrations;
import java.io.PrintStream;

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
        if (args.length == 0) {
            out.println("БАТОН");
            return 0;
        }
        return BatonCli.run(args, System.in, out, Integrations.unavailable());
    }
}
