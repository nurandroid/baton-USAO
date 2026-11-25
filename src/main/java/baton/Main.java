package baton;

import java.io.PrintStream;

public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        run(args, System.out);
    }

    static void run(String[] args, PrintStream out) {
        out.println("БАТОН");
    }
}
