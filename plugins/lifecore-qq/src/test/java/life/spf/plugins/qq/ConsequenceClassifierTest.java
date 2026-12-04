package life.spf.plugins.qq;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConsequenceClassifierTest {
    private final ConsequenceClassifier c = new ConsequenceClassifier();

    @Test void plainPrivateNotificationIsLowEverythingElseIsHigh() {
        // Plain acknowledgement in a private chat → LOW.
        assertEquals(ConsequenceClassifier.Tier.LOW, c.classify("收到，明天就到", MessageInbox.Kind.PRIVATE).tier());
        assertEquals(ConsequenceClassifier.Tier.LOW, c.classify("好的知道了谢谢", MessageInbox.Kind.PRIVATE).tier());

        // Any group message → HIGH regardless of content.
        assertEquals(ConsequenceClassifier.Tier.HIGH, c.classify("收到", MessageInbox.Kind.GROUP).tier());

        // Invitation → HIGH.
        var invite = c.classify("周末一起去打球吗", MessageInbox.Kind.PRIVATE);
        assertEquals(ConsequenceClassifier.Tier.HIGH, invite.tier());
        assertEquals("invite", invite.category());

        // Commitment → HIGH.
        assertEquals("commitment", c.classify("这个我来负责，周五前交给你", MessageInbox.Kind.PRIVATE).category());

        // Money → HIGH.
        assertEquals("money", c.classify("帮我转账200元", MessageInbox.Kind.PRIVATE).category());

        // Privacy → HIGH.
        assertEquals("privacy", c.classify("把你身份证号发我", MessageInbox.Kind.PRIVATE).category());
        assertEquals(ConsequenceClassifier.Tier.HIGH, c.classify("我手机 13800000000", MessageInbox.Kind.PRIVATE).tier());
    }
}
