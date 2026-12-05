package life.spf.agent;

import life.spf.model.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HistoryReplayTest {
    @Test void repairsOnlyTheCurrentToolRound() {
        var first = ChatMessage.assistant("", List.of(new ToolCall("x", "read", "{}"),
            new ToolCall("y", "write", "{}")));
        var next = ChatMessage.assistant("", List.of(new ToolCall("y", "read", "{}")));
        var result = ChatMessage.tool("x", "one");
        var finalResult = ChatMessage.tool("y", "two");
        var replay = HistoryReplay.prepare(List.of(result, first, result, result, next, finalResult));
        assertEquals(List.of(first, result), replay.subList(0, 2));
        assertEquals("y", replay.get(2).toolCallId());
        assertTrue(replay.get(2).text().contains("状态未知"));
        assertEquals(List.of(next, finalResult), replay.subList(3, replay.size()));
    }

    @Test void sessionsAreIsolatedAndBounded() throws Exception {
        var transcript = Transcript.inMemory();
        var first = ChatMessage.user("first");
        var second = ChatMessage.user("second");
        transcript.append("a", List.of(first, second));
        transcript.append("b", List.of(first));
        assertEquals(List.of(second), transcript.history("a", 1));
        assertEquals(List.of(first), transcript.history("b", 100));
        assertTrue(transcript.history("unknown", 10).isEmpty());
    }
}
