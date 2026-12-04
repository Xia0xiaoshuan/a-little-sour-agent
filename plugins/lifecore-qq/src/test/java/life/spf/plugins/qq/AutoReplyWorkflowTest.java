package life.spf.plugins.qq;

import life.spf.Ledger;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class AutoReplyWorkflowTest {
    @TempDir Path root;

    private MessageInbox.Stored privateMsg(String id, String sender, String body) {
        return new MessageInbox.Stored("qq", id, sender, body, Instant.now(), "pending",
            MessageInbox.Kind.PRIVATE, false, MessageInbox.Mention.DIRECT);
    }

    @Test void autoSendsOnlyAuthorizedMasteredLowConsequenceAndNeverDoubleReplies() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        var sent = new ArrayList<String>();

        // 插件拿不到内核的 LifeTwinRuntime：作用域由上下文给出，授权表按作用域建。
        var context = new TestContext(data, project);
        String scope = context.scope();

        try (var drafts = new DraftQueue(data);
             var auth = new ReplyAuthorization(data, scope)) {

            AutoReplyWorkflow.Drafter drafter = (ctx, body) -> "草稿回复: " + body;
            AutoReplyWorkflow.Sender sender = (contact, text) -> { sent.add(contact + "|" + text); return "r" + sent.size(); };
            var mastered = new HashSet<String>();
            AutoReplyWorkflow.MasteryCheck mastery = mastered::contains;
            var ledger = new Ledger(root.resolve("ledger"), false);

            var flow = new AutoReplyWorkflow(context, "10001", drafts, auth,
                new ConsequenceClassifier(), drafter, sender, mastery, ledger);

            var friend = "555";
            var scenario = "qq-reply:private:555";

            // 1) Not authorized, not mastered → DRAFT_ONLY.
            var r1 = flow.handle(privateMsg("m1", friend, "我到楼下了"));
            assertEquals(AutoReplyGate.Decision.DRAFT_ONLY, r1.decision());
            assertEquals(DraftQueue.Status.DRAFT, r1.status());
            assertTrue(sent.isEmpty());

            // 2) Authorize + master the scenario; a low-consequence notice now auto-sends.
            auth.authorize(friend, scenario);
            mastered.add(scenario);
            var r2 = flow.handle(privateMsg("m2", friend, "资料我放你桌上了"));
            assertEquals(AutoReplyGate.Decision.AUTO_SEND, r2.decision());
            assertEquals(DraftQueue.Status.SENT, r2.status());
            assertEquals(1, sent.size());
            assertEquals("555|草稿回复: 资料我放你桌上了", sent.get(0));

            // 3) Re-delivering m2 does NOT send again (idempotent).
            var replay = flow.handle(privateMsg("m2", friend, "资料我放你桌上了"));
            assertEquals(DraftQueue.Status.SENT, replay.status());
            assertEquals(1, sent.size());

            // 4) An invitation from the same (authorized+mastered) friend stays a draft (high consequence).
            var r4 = flow.handle(privateMsg("m3", friend, "周末一起吃饭吗"));
            assertEquals(AutoReplyGate.Decision.DRAFT_ONLY, r4.decision());
            assertEquals(1, sent.size());

            // 5) A different, unauthorized friend never auto-sends even for a plain notice.
            var r5 = flow.handle(privateMsg("m4", "999", "东西收到了"));
            assertEquals(AutoReplyGate.Decision.DRAFT_ONLY, r5.decision());
            assertEquals(1, sent.size());

            // Ledger recorded the auto-send.
            assertTrue(Files.readString(ledger.file()).contains("auto-send"));
        }
    }

    @Test void unknownReceiptParksInReviewInsteadOfResending() throws Exception {
        Path data = root.resolve("d2");
        Path project = Files.createDirectory(root.resolve("p2"));
        var context = new TestContext(data, project);
        String scope = context.scope();
        try (var drafts = new DraftQueue(data);
             var auth = new ReplyAuthorization(data, scope)) {
            var friend = "7";
            var scenario = "qq-reply:private:7";
            auth.authorize(friend, scenario);

            AutoReplyWorkflow.Sender boom = (c, t) -> { throw new IllegalStateException("timeout"); };
            var flow = new AutoReplyWorkflow(context, "1", drafts, auth, new ConsequenceClassifier(),
                (ctx, body) -> "好的", boom, s -> true, null);

            var r = flow.handle(privateMsg("m1", friend, "到了吗"));
            assertEquals(DraftQueue.Status.REVIEW, r.status());
            // The parked draft is not re-sent on a replay.
            var replay = flow.handle(privateMsg("m1", friend, "到了吗"));
            assertEquals(DraftQueue.Status.REVIEW, replay.status());
        }
    }
}
