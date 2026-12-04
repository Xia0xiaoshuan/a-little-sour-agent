package life.spf.plugins.qq;

import life.spf.ActionLoop;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class QQToolsTest {
    @TempDir Path root;

    @Test void repliesAreConfirmedThenEarnAutonomyPerScenario() throws Exception {
        Path data = root.resolve("db");
        Path project = Files.createDirectory(root.resolve("proj"));
        var sent = new ArrayList<String>();
        QQTools.Sender sender = (target, text, group) -> {
            sent.add((group ? "group" : "priv") + ":" + target + ":" + text);
            return "ok";
        };
        var qq = new QQTools(sender);

        assertEquals(ActionLoop.Risk.CONFIRM, QQTools.POLICY.tierOf("reply-private"));
        assertEquals(ActionLoop.Risk.FORBIDDEN, QQTools.POLICY.tierOf("add-friend"));

        // Threshold 2: two confirmed private replies make the "reply-private-friend" scenario autonomous.
        try (var loop = new ActionLoop(data, qq.registry(), QQTools.POLICY, 2)) {
            // Round 1: reply waits for confirmation.
            var p1 = loop.propose(project, "回复好友", List.of(
                new ActionLoop.StepRequest("reply-private", "12345|好的，收到", "回复好友的消息", "reply-private-friend")));
            assertEquals("proposed", loop.step(p1.id(), 0).state());
            loop.confirm(p1.id(), 0);
            assertEquals("done", loop.run(p1.id()).state());

            // Round 2: confirm again → mastered.
            var p2 = loop.propose(project, "回复好友", List.of(
                new ActionLoop.StepRequest("reply-private", "12345|明天见", "回复好友的消息", "reply-private-friend")));
            loop.confirm(p2.id(), 0);
            loop.run(p2.id());
            assertTrue(loop.mastery(project, "reply-private-friend").autonomous());

            // Round 3: now autonomous — reply self-confirms and sends with no human step.
            var p3 = loop.propose(project, "回复好友", List.of(
                new ActionLoop.StepRequest("reply-private", "12345|好", "回复好友的消息", "reply-private-friend")));
            assertEquals("confirmed", loop.step(p3.id(), 0).state());
            assertEquals("mastery", loop.step(p3.id(), 0).confirmedBy());
            assertEquals("done", loop.run(p3.id()).state());

            assertEquals(List.of("priv:12345:好的，收到", "priv:12345:明天见", "priv:12345:好"), sent);

            // A forbidden action is rejected at propose time no matter what.
            assertThrows(IllegalArgumentException.class, () -> loop.propose(project, "加好友", List.of(
                new ActionLoop.StepRequest("add-friend", "999|hi", "加好友", "x"))));
        }
    }

    @Test void rejectsMalformedReplyArguments() throws Exception {
        var qq = new QQTools((t, x, g) -> "ok");
        var reply = qq.registry().get("reply-private");
        assertThrows(IllegalArgumentException.class, () -> reply.run("noseparator"));
        assertThrows(IllegalArgumentException.class, () -> reply.run("12345|"));
        assertThrows(IllegalArgumentException.class, () -> reply.run("|text"));
    }
}
