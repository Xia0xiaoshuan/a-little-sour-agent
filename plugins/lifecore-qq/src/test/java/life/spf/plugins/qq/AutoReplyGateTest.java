package life.spf.plugins.qq;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AutoReplyGateTest {
    private final ConsequenceClassifier c = new ConsequenceClassifier();

    private AutoReplyGate.Decision decide(boolean auth, boolean mastered, String body, MessageInbox.Kind kind) {
        return AutoReplyGate.decide(auth, mastered, c.classify(body, kind)).decision();
    }

    @Test void autoSendOnlyWhenAllThreeHold() {
        // All three: authorized + mastered + low → AUTO_SEND.
        assertEquals(AutoReplyGate.Decision.AUTO_SEND,
            decide(true, true, "收到，明天到", MessageInbox.Kind.PRIVATE));

        // Missing any one → DRAFT_ONLY.
        assertEquals(AutoReplyGate.Decision.DRAFT_ONLY, decide(false, true, "收到", MessageInbox.Kind.PRIVATE));
        assertEquals(AutoReplyGate.Decision.DRAFT_ONLY, decide(true, false, "收到", MessageInbox.Kind.PRIVATE));

        // High consequence overrides authorization + mastery → DRAFT_ONLY.
        assertEquals(AutoReplyGate.Decision.DRAFT_ONLY, decide(true, true, "周末一起吃饭吗", MessageInbox.Kind.PRIVATE));
        // Group is always high → DRAFT_ONLY even if authorized + mastered.
        assertEquals(AutoReplyGate.Decision.DRAFT_ONLY, decide(true, true, "收到", MessageInbox.Kind.GROUP));

        // Consequence is checked first, so the reason names it.
        var high = AutoReplyGate.decide(true, true, c.classify("转账100元", MessageInbox.Kind.PRIVATE));
        assertEquals(AutoReplyGate.Decision.DRAFT_ONLY, high.decision());
        assertTrue(high.reason().contains("后果"));
    }
}
