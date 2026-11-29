package baton.agent;

/** Роль вернула UNABLE: задание невыполнимо, прогон прекращается с указанной причиной. */
public final class AgentUnable extends Exception {

    public AgentUnable(String role, String reason) {
        super("UNABLE (" + role + "): " + reason);
    }
}
