package life.spf.plugins.qq;

/**
 * Decides, for one group message, what the assistant should do: handle a configured standing report,
 * draft a reply for the user to approve, remind the user to deal with it themselves, or ignore it.
 * It composes the three independent judges already built — {@link StandingReport} (is this a
 * configured recurring report?), {@link MessageTriage} (does it concern the user?), and
 * {@link ConsequenceClassifier} (how risky is acting?) — into a single, model-free decision.
 *
 * <p>Policy (user-chosen, consequence-graded): a matched standing report is auto-handled; a relevant
 * low-consequence message is drafted for confirmation; anything high-consequence, or only loosely
 * relevant, is surfaced as a reminder and never answered automatically; noise is dropped.
 */
public final class GroupMessageRouter {
    public enum Action { AUTO_REPORT, DRAFT_REPLY, REMIND, IGNORE }
    public record Decision(Action action, String reason, String scenario) {}

    private final StandingReport reports;
    private final MessageTriage triage;
    private final ConsequenceClassifier consequence;

    /**
     * @param reports 固定汇报配置（已经绑定到项目作用域）
     * @param triage  来意研判（已经绑定到记忆端口与作用域）
     */
    public GroupMessageRouter(StandingReport reports, MessageTriage triage) {
        this.reports = reports;
        this.triage = triage;
        this.consequence = new ConsequenceClassifier();
    }

    /** Route one group message. {@code groupId} comes from the OneBot event; {@code message} carries triage metadata. */
    public Decision route(long groupId, MessageInbox.Stored message) throws Exception {
        // 1) A configured standing report takes precedence — it is explicitly set up and low-risk.
        var report = reports.match(groupId, message.body());
        if (report.isPresent())
            return new Decision(Action.AUTO_REPORT, "命中固定汇报", report.get().scenario());

        // 2) Relevance to the user.
        var verdict = triage.assess(message);
        if (verdict.relevance() == MessageTriage.Relevance.NOISE)
            return new Decision(Action.IGNORE, verdict.reason(), null);

        // 3) Consequence decides remind-vs-draft for relevant messages. Drafting (not sending) a
        // group reply is fine, so judge by content alone rather than the strict group=HIGH send rule.
        var tier = consequence.classifyContent(message.body());
        if (tier.tier() == ConsequenceClassifier.Tier.HIGH)
            return new Decision(Action.REMIND, "后果偏高(" + tier.reason() + ")，建议你亲自处理", null);
        if (verdict.relevance() == MessageTriage.Relevance.RELEVANT)
            return new Decision(Action.DRAFT_REPLY, "与你相关且低后果，已起草待确认", null);
        // MAYBE + low consequence: worth a glance, but not confident enough to draft.
        return new Decision(Action.REMIND, "可能与你有关，提醒你看看", null);
    }
}
