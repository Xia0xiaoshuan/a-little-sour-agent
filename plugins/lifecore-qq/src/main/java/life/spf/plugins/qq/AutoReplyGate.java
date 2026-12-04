package life.spf.plugins.qq;

import life.spf.ActionLoop;

/**
 * The combined "consequence × mastery" decision. A reply may be sent autonomously only when all
 * three independent conditions hold:
 * <ol>
 *   <li>the user has authorized this contact + scenario ({@link ReplyAuthorization}),</li>
 *   <li>the scenario is mastered ({@link ActionLoop.Mastery#autonomous()}), and</li>
 *   <li>the drafted reply is LOW consequence ({@link ConsequenceClassifier}).</li>
 * </ol>
 * If any one fails, the reply is held as a draft for the user. Keeping this a small pure decision
 * makes the rule auditable and impossible for a drafting model to bypass.
 */
public final class AutoReplyGate {
    public enum Decision { AUTO_SEND, DRAFT_ONLY }
    public record Outcome(Decision decision, String reason) {}

    public static Outcome decide(boolean authorized, boolean mastered, ConsequenceClassifier.Verdict consequence) {
        if (consequence.tier() == ConsequenceClassifier.Tier.HIGH)
            return new Outcome(Decision.DRAFT_ONLY, "后果偏高(" + consequence.reason() + ")，留草稿人工确认");
        if (!authorized)
            return new Outcome(Decision.DRAFT_ONLY, "该联系人/场景未授权自动回复，留草稿");
        if (!mastered)
            return new Outcome(Decision.DRAFT_ONLY, "该场景尚未达到掌握度，留草稿待确认");
        return new Outcome(Decision.AUTO_SEND, "低后果 + 已授权 + 已掌握，允许自动回复");
    }
}
