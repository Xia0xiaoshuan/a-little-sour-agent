package life.spf;

import life.spf.model.ChatMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 侧栏历史要在新旧两种存储之间按时间合并。
 *
 * <p>曾经的实现是「新表有数据就完全忽略旧表」，结果是用户在一个老对话里发一句话，
 * 屏幕上之前的历史全部消失。这个测试把那个场景钉死。
 */
class ChatHistoryMergeTest {
    @TempDir Path root;

    @Test void anOldChatKeepsItsHistoryAfterANewMessage() throws Exception {
        String url = "jdbc:h2:file:" + root.resolve("db");
        try (var memory = new Memory(url)) {
            // 旧版本写的两轮对话
            memory.saveTurn("p", "@workbench", "fp", "旧问题一", "旧回答一", "deepseek-v4-flash");
            memory.saveTurn("p", "@workbench", "fp", "旧问题二", "旧回答二", "deepseek-v4-flash");

            var before = memory.chatMessages("p", "@workbench", 50);
            assertEquals(4, before.size(), "旧对话看不到新消息之前应当有 4 条：" + before);

            // 新代码在这个会话上写一条
            memory.appendAgentMessages("p", "@workbench",
                List.of(ChatMessage.user("新问题"), ChatMessage.assistant("新回答", null)));

            var after = memory.chatMessages("p", "@workbench", 50);
            assertEquals(6, after.size(), "新旧必须合并，而不是旧的被顶掉：" + after);
            assertEquals("旧问题一", after.get(0).content(), "旧消息应当排在最前");
            assertEquals("新问题", after.get(4).content());
            assertEquals("新回答", after.get(5).content());
            assertTrue(after.stream().anyMatch(m -> m.content().equals("旧回答二")));
        }
    }

    @Test void aLegacyOnlyChatStillWorks() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("legacy"))) {
            memory.saveTurn("p", "s", "fp", "只有旧消息", "只有旧回答", "m");
            var rows = memory.chatMessages("p", "s", 50);
            assertEquals(2, rows.size());
            assertEquals("user", rows.get(0).role());
            assertEquals("assistant", rows.get(1).role());
        }
    }

    @Test void anAgentOnlyChatStillWorks() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("agent"))) {
            memory.appendAgentMessages("p", "s",
                List.of(ChatMessage.user("问"), ChatMessage.assistant("答", null)));
            var rows = memory.chatMessages("p", "s", 50);
            assertEquals(2, rows.size());
            assertEquals("问", rows.get(0).content());
        }
    }

    @Test void theWindowKeepsTheMostRecentMessages() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("window"))) {
            for (int i = 1; i <= 5; i++)
                memory.saveTurn("p", "s", "fp", "旧问 " + i, "旧答 " + i, "m");
            var rows = memory.chatMessages("p", "s", 4);
            assertEquals(4, rows.size(), rows.toString());
            assertEquals("旧问 4", rows.get(0).content());
            assertEquals("旧答 5", rows.get(3).content());
        }
    }

    @Test void anEmptySessionReturnsNothing() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("empty"))) {
            assertTrue(memory.chatMessages("p", "nobody", 50).isEmpty());
        }
    }
}
