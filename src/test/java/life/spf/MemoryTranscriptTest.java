package life.spf;

import life.spf.model.ChatMessage;
import life.spf.model.ChatReply;
import life.spf.model.ToolCall;
import life.spf.model.Usage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 提供方有一条硬性约束：role=tool 的消息必须紧跟在带 tool_calls 的 assistant 消息之后。
 * 按条数截断历史时切口可能落在工具调用中间，这里保证截断后的历史仍然合法。
 */
class MemoryTranscriptTest {
    private static ChatMessage user(String text) { return ChatMessage.user(text); }

    private static ChatMessage call(String id) {
        return ChatMessage.assistant("", List.of(new ToolCall(id, "read_file", "{\"path\":\"a\"}")));
    }

    private static ChatMessage result(String id) { return ChatMessage.tool(id, "内容"); }

    @Test void aCutThroughAToolRoundDropsTheOrphanedResults() {
        // 真实顺序：user → assistant(tool_calls) → tool → user
        // 窗口正好从头切掉 user 与 assistant，只剩孤立的 tool。
        var sliced = List.of(result("c1"), user("下一个问题"));
        var trimmed = MemoryTranscript.trimToValidStart(sliced);

        assertEquals(1, trimmed.size(), trimmed.toString());
        assertEquals(ChatMessage.Role.USER, trimmed.get(0).role(),
            "截断后不能以 role=tool 开头，否则提供方会返回 HTTP 400");
    }

    @Test void consecutiveOrphanedResultsAreAllDropped() {
        var sliced = List.of(result("c1"), result("c2"), result("c3"), user("问题"));
        var trimmed = MemoryTranscript.trimToValidStart(sliced);
        assertEquals(1, trimmed.size());
        assertEquals(ChatMessage.Role.USER, trimmed.get(0).role());
    }

    @Test void aValidHistoryIsLeftUntouched() {
        var valid = List.of(user("问题"), call("c1"), result("c1"), ChatMessage.assistant("答", null));
        assertEquals(valid, MemoryTranscript.trimToValidStart(valid));
    }

    @Test void historyStartingWithAnAssistantToolCallIsFine() {
        // 从 assistant(tool_calls) 开始是合法的：它就是工具结果的"前一条"。
        var valid = List.of(call("c1"), result("c1"), ChatMessage.assistant("答", null));
        assertEquals(valid, MemoryTranscript.trimToValidStart(valid));
    }

    @Test void anEmptyHistoryStaysEmpty() {
        assertTrue(MemoryTranscript.trimToValidStart(List.of()).isEmpty());
        assertTrue(MemoryTranscript.trimToValidStart(List.of(result("c1"))).isEmpty());
    }

    @Test void aLongConversationNeverStartsWithAToolMessage() throws Exception {
        // 端到端：写入多轮工具调用，用不同窗口大小读取，开头永远是合法消息。
        var dir = java.nio.file.Files.createTempDirectory("transcript");
        try (var memory = new Memory("jdbc:h2:file:" + dir.resolve("db"))) {
            var scope = "p";
            var transcript = new MemoryTranscript(memory, scope);
            for (int round = 0; round < 5; round++) {
                var batch = new ArrayList<ChatMessage>();
                batch.add(user("第 " + round + " 个问题"));
                batch.add(call("c" + round));
                batch.add(result("c" + round));
                batch.add(ChatMessage.assistant("第 " + round + " 个回答", null));
                transcript.append("s", batch);
            }
            for (int window = 1; window <= 22; window++) {
                var history = transcript.history("s", window);
                if (!history.isEmpty()) {
                    assertNotEquals(ChatMessage.Role.TOOL, history.get(0).role(),
                        "窗口 " + window + " 的历史以 role=tool 开头：" + history);
                }
            }
        }
    }

    @Test void aLegacySessionKeepsItsContextAfterUpgrade() throws Exception {
        // 旧版本把问答存在 conversation 表里；升级后接着聊不能突然失忆。
        var dir = java.nio.file.Files.createTempDirectory("transcript3");
        try (var memory = new Memory("jdbc:h2:file:" + dir.resolve("db"))) {
            memory.saveTurn("p", "old", "fp", "旧问题：入口在哪", "旧回答：在 src/main.ts", "m");
            var transcript = new MemoryTranscript(memory, "p");

            var history = transcript.history("old", 20);

            assertEquals(2, history.size(), history.toString());
            assertEquals(ChatMessage.Role.USER, history.get(0).role());
            assertEquals("旧问题：入口在哪", history.get(0).text());
            assertEquals(ChatMessage.Role.ASSISTANT, history.get(1).role());
            assertTrue(history.get(1).text().contains("src/main.ts"));
        }
    }

    @Test void aLegacyWindowNeverStartsWithAnAnswer() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("transcript4");
        try (var memory = new Memory("jdbc:h2:file:" + dir.resolve("db"))) {
            for (int i = 0; i < 4; i++)
                memory.saveTurn("p", "old", "fp", "问 " + i, "答 " + i, "m");
            var transcript = new MemoryTranscript(memory, "p");

            var history = transcript.history("old", 3);

            assertFalse(history.isEmpty());
            assertEquals(ChatMessage.Role.USER, history.get(0).role(),
                "窗口从中间切起时，不能以无源的助手回答开头：" + history);
        }
    }

    @Test void usageAndRepliesRoundTrip() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("transcript2");
        try (var memory = new Memory("jdbc:h2:file:" + dir.resolve("db"))) {
            var transcript = new MemoryTranscript(memory, "p");
            transcript.append("s", List.of(
                ChatMessage.user("问"), call("c1"), result("c1"),
                ChatMessage.assistant("答", null)));
            transcript.recordUsage("s", new Usage(120, 30));

            var history = transcript.history("s", 10);
            assertEquals(4, history.size());
            assertEquals("c1", history.get(1).toolCalls().get(0).id());
            assertEquals("c1", history.get(2).toolCallId());
        }
    }

    @Test void aReplyCarriesThroughAsAStoredAssistantMessage() {
        var reply = new ChatReply("答案", null, new Usage(5, 6), false);
        var message = ChatMessage.assistant(reply.text(), reply.toolCalls());
        assertEquals("答案", message.text());
    }
}
