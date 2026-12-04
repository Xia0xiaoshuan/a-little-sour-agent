package life.spf.plugins.qq;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class DraftQueueTest {
    @TempDir Path root;

    @Test void draftsAreIdempotentPerInboundMessageAndCannotDoubleSend() throws Exception {
        Path data = root.resolve("db");
        try (var q = new DraftQueue(data)) {
            // Same inbound message processed twice → one draft (idempotent by account/conversation/inbound-id).
            var d1 = q.draftFor("10001", "private:55", "msg-1", "在吗", "草稿：在的");
            var d2 = q.draftFor("10001", "private:55", "msg-1", "在吗", "草稿：在的（重复投递）");
            assertEquals(d1.id(), d2.id());
            assertEquals("草稿：在的", d2.text());          // original draft kept, not overwritten
            assertEquals(DraftQueue.Status.DRAFT, d2.status());

            // Edit then send.
            q.edit(d1.id(), "在的，马上回复你");
            var sending = q.beginSend(d1.id());
            assertEquals(DraftQueue.Status.SENDING, sending.status());
            // A second send attempt cannot claim a non-DRAFT.
            assertThrows(IllegalStateException.class, () -> q.beginSend(d1.id()));
            var sent = q.markSent(d1.id(), "receipt-900");
            assertEquals(DraftQueue.Status.SENT, sent.status());
            assertEquals("receipt-900", sent.receipt());

            // Re-processing the same inbound message after it was sent still returns the SENT row — no new reply.
            var again = q.draftFor("10001", "private:55", "msg-1", "在吗", "x");
            assertEquals(DraftQueue.Status.SENT, again.status());
            assertEquals(d1.id(), again.id());
        }

        // Restart replay: the draft/send record persists, so a replayed message does not resend.
        try (var q = new DraftQueue(data)) {
            var replay = q.draftFor("10001", "private:55", "msg-1", "在吗", "x");
            assertEquals(DraftQueue.Status.SENT, replay.status());
        }
    }

    @Test void receiptTimeoutParksInReviewNotResend() throws Exception {
        Path data = root.resolve("d2");
        try (var q = new DraftQueue(data)) {
            var d = q.draftFor("1", "private:2", "m", "hi", "draft");
            q.beginSend(d.id());
            var review = q.markReview(d.id());            // send result unknown
            assertEquals(DraftQueue.Status.REVIEW, review.status());
            assertEquals(1, q.byStatus("1", DraftQueue.Status.REVIEW).size());
            // A parked draft is not DRAFT, so it cannot be silently resent.
            assertThrows(IllegalStateException.class, () -> q.beginSend(d.id()));
            // It can be discarded after manual check.
            assertEquals(DraftQueue.Status.DISCARDED, q.discard(d.id()).status());
        }
    }
}
