package baton.agent;

import java.util.regex.Pattern;

/** Исчерпан подписочный лимит CLI: прогон останавливается с причиной, платное продолжение не включается. */
public final class SubscriptionLimit extends AgentFailure {

    private static final Pattern LIMIT = Pattern.compile(
            "(?i)(usage limit|rate limit|limit reached|hit your .{0,20}limit|quota (exceeded|exhausted)"
                    + "|insufficient_quota|out of (credits|usage)|too many requests)");

    public SubscriptionLimit(String what, String detail) {
        super(what + ": исчерпан подписочный лимит — " + detail);
    }

    static boolean matches(String... texts) {
        return LIMIT.matcher(String.join("\n", texts)).find();
    }
}
