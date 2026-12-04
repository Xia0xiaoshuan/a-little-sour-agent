package life.spf.plugins.qq;

import life.spf.Ledger;
import life.spf.ext.ExtensionContext;

/**
 * The QQ autonomous-reply pipeline, wiring the five bricks into one decision per inbound message:
 * limit context (E) → draft with the model → classify consequence (C) → check authorization (A) and
 * mastery → decide (D) → either auto-send and record, or leave an idempotent draft (B) for the user.
 *
 * <p>The model only writes the draft text; whether it may be sent is decided by the independent
 * rules, so a persuasive draft can never let the model send something it should not. Drafting and
 * sending are injected ports, so the whole pipeline is testable offline and the real NapCat sender
 * drops in unchanged.
 */
public final class AutoReplyWorkflow {
    /** Writes a reply draft from the bounded context and the incoming message. */
    public interface Drafter { String draft(String contextText, String inboundBody) throws Exception; }
    /** Sends a reply to a contact and returns a receipt; throws if delivery is unconfirmed. */
    public interface Sender { String send(String contact, String text) throws Exception; }
    /** Reports whether the scenario has reached autonomous mastery (usually backed by ActionLoop). */
    public interface MasteryCheck { boolean isAutonomous(String scenario) throws Exception; }

    public record Result(AutoReplyGate.Decision decision, String reason, long draftId,
                         DraftQueue.Status status, String receipt, boolean modelUsed) {}

    private final String account;
    private final DraftQueue drafts;
    private final ReplyAuthorization auth;
    private final ReplyContext context;
    private final ConsequenceClassifier consequence;
    private final Drafter drafter;
    private final Sender sender;
    private final MasteryCheck mastery;
    private final Ledger ledger; // optional

    /**
     * @param context 内核上下文：起草要的人设、会话历史、项目事实都从这里来，作用域也由它给出
     * @param ledger  决策留痕；没装的时候只少一份记录，不影响判断
     */
    public AutoReplyWorkflow(ExtensionContext context, String account, DraftQueue drafts,
                             ReplyAuthorization auth, ConsequenceClassifier consequence, Drafter drafter,
                             Sender sender, MasteryCheck mastery, Ledger ledger) {
        this.account = account;
        this.drafts = drafts;
        this.auth = auth;
        this.context = new ReplyContext(context);
        this.consequence = consequence;
        this.drafter = drafter;
        this.sender = sender;
        this.mastery = mastery;
        this.ledger = ledger;
    }

    /** Process one inbound message: draft, decide, and auto-send or hold a draft. Idempotent per message. */
    public Result handle(MessageInbox.Stored message) throws Exception {
        String contact = message.sender() == null ? "unknown" : message.sender();
        String conversation = (message.kind() == MessageInbox.Kind.GROUP ? "group:" : "private:") + contact;
        String scenario = "qq-reply:" + conversation;
        String session = "@qq/" + account + "/" + conversation;

        // If this message already has a draft that was sent/queued, do nothing (no double reply).
        var existing = drafts.draftFor(account, conversation, message.id(), message.body(), "（待起草）");
        if (existing.status() != DraftQueue.Status.DRAFT || !existing.text().equals("（待起草）")) {
            return new Result(AutoReplyGate.Decision.DRAFT_ONLY, "该消息已处理过，不重复回复",
                existing.id(), existing.status(), existing.receipt(), false);
        }

        // Draft with the model over bounded, conversation-scoped context.
        var assembled = context.assemble(session, message.body());
        String draftText = drafter.draft(assembled.text(), message.body());
        if (draftText == null || draftText.isBlank()) throw new IllegalStateException("Drafter returned no text");
        var draft = drafts.edit(existing.id(), draftText);

        // Independent gate: consequence × authorization × mastery.
        var verdict = consequence.classify(message.body(), message.kind());
        boolean authorized = auth.isAuthorized(contact, scenario);
        boolean autonomous = mastery.isAutonomous(scenario);
        var outcome = AutoReplyGate.decide(authorized, autonomous, verdict);

        if (outcome.decision() == AutoReplyGate.Decision.DRAFT_ONLY) {
            log("draft", scenario, verdict, outcome.reason(), "留草稿待人工");
            return new Result(outcome.decision(), outcome.reason(), draft.id(), DraftQueue.Status.DRAFT, null, true);
        }

        // AUTO_SEND: claim, send, record. Unknown receipt parks in REVIEW, never blind-resends.
        drafts.beginSend(draft.id());
        String receipt;
        try {
            receipt = sender.send(contact, draft.text());
        } catch (Exception failure) {
            drafts.markReview(draft.id());
            log("review", scenario, verdict, outcome.reason(), "发送结果未知: " + failure.getClass().getSimpleName());
            return new Result(AutoReplyGate.Decision.AUTO_SEND, "发送结果未知，已转待核对", draft.id(), DraftQueue.Status.REVIEW, null, true);
        }
        var sent = drafts.markSent(draft.id(), receipt);
        log("auto-send", scenario, verdict, outcome.reason(), "回执 " + receipt);
        return new Result(AutoReplyGate.Decision.AUTO_SEND, outcome.reason(), sent.id(), sent.status(), receipt, true);
    }

    private void log(String event, String scenario, ConsequenceClassifier.Verdict v, String reason, String outcome) {
        if (ledger == null) return;
        try {
            ledger.record(new Ledger.Entry(event, scenario, v.tier().name(), "auto-reply", reason, outcome));
        } catch (Exception ignored) {
            System.getLogger(AutoReplyWorkflow.class.getName()).log(System.Logger.Level.WARNING, "ledger write failed: " + event);
        }
    }
}
