package life.spf;

import life.spf.model.ChatMessage;
import life.spf.model.ToolCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 侧栏会话列表必须认新架构写的那张表。
 *
 * <p>回归的现场是这样的：用户聊了一整天，侧栏里一条新对话都看不到，但数据一直在库里。
 * 原因是列表的「第一句话」只从老表 {@code conversation} 取，而 {@code AgentLoop} 只写
 * {@code agent_message}——first 为 null 就被当成空对话，前端再按 empty 过滤掉。
 * 这些用例把「新对话必须出现」「压缩检查点不能当标题」「摘要水位线只取新消息」钉住。
 */
class MemoryChatListTest {
    @TempDir Path root;

    private static ChatMessage user(String text) { return ChatMessage.user(text); }
    private static ChatMessage assistant(String text) { return ChatMessage.assistant(text, null); }

    @Test void agentWrittenChatIsListedWithItsFirstQuestion() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("listed"))) {
            String project = "p1";
            String s1 = memory.newChat(project);
            memory.appendAgentMessages(project, s1,
                List.of(user("帮我把压缩逻辑改成按 token 预算"), assistant("好，先看尾部预算怎么算。")));

            var chats = memory.chats(project);

            var chat = chats.stream().filter(c -> c.id().equals(s1)).findFirst().orElseThrow();
            assertFalse(chat.empty(), "有消息的对话不能算空，否则侧栏会把它藏起来");
            assertTrue(chat.title().contains("帮我把压缩逻辑"), "没有摘要时用第一句用户原话当标题：" + chat.title());
        }
    }

    @Test void aChatWithOnlyAnAgentReplyStillCounts() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("replyonly"))) {
            String project = "p2";
            String s2 = memory.newChat(project);
            memory.appendAgentMessages(project, s2, List.of(assistant("我先解释一下能力边界。")));

            var chat = memory.chats(project).stream().filter(c -> c.id().equals(s2)).findFirst().orElseThrow();

            assertFalse(chat.empty(), "只要表里有行就不是空对话");
        }
    }

    @Test void compactionCheckpointIsNotUsedAsTheTitle() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("checkpoint"))) {
            String project = "p3";
            String s3 = memory.newChat(project);
            memory.appendAgentMessages(project, s3, List.of(
                user("真正的问题在这里"),
                user(LifeContext.CHECKPOINT_MARKER + "\n压缩出来的背景"),
                assistant("收到了")));

            var chat = memory.chats(project).stream().filter(c -> c.id().equals(s3)).findFirst().orElseThrow();

            assertTrue(chat.title().contains("真正的问题"), "标题要跳过压缩检查点：" + chat.title());
        }
    }

    @Test void digestReadsAgentMessagesAndRespectsTheWatermark() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("digest"))) {
            String project = "p4";
            memory.appendAgentMessages(project, "s4", List.of(
                user("第一个问题"),
                ChatMessage.assistant("", List.of(new ToolCall("c1", "read_file", "{}"))),
                ChatMessage.tool("c1", "工具结果不该喂给摘要器"),
                assistant("第一个回答")));

            var batch = memory.digestBatch(project, "s4");

            assertNotNull(batch, "新架构的对话也要能生成标题素材");
            assertTrue(batch.evidence().contains("第一个问题"), batch.evidence());
            assertTrue(batch.evidence().contains("第一个回答"), batch.evidence());
            assertTrue(batch.evidence().contains("调用了工具"), "工具行要压成一句话而不是整段输出：" + batch.evidence());
            assertFalse(batch.evidence().contains("工具结果不该喂给摘要器"), "工具正文不该进摘要素材");

            memory.saveDigest(project, "s4", batch.last(), "标题", "摘要");
            assertNull(memory.digestBatch(project, "s4"), "水位线之后没有新消息，就不该重复摘要");

            memory.appendAgentMessages(project, "s4", List.of(user("第二个问题"), assistant("第二个回答")));
            var next = memory.digestBatch(project, "s4");
            assertNotNull(next);
            assertFalse(next.evidence().contains("第一个问题"), "只取水位线之后的新内容：" + next.evidence());
            assertTrue(next.evidence().contains("第二个问题"), next.evidence());
        }
    }

    @Test void digestIgnoresSessionsWithoutAUserTurn() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("nouser"))) {
            memory.appendAgentMessages("p5", "s5", List.of(assistant("只有助手说过话")));
            assertNull(memory.digestBatch("p5", "s5"), "没有用户消息就没有可摘要的内容");
        }
    }

    @Test void fallbackTitleTurnsALinkIntoReadableText() {
        // 摘要还没生成时，用户看到的第一句常常是个链接——直接搬上侧栏像是标题坏了。
        assertEquals("链接，去不了比赛，有没有别的",
            Memory.cleanTitle("https://ctfd.tuctf.com/register，去不了比赛，有没有别的"));
        assertEquals("帮我改压缩逻辑", Memory.cleanTitle("  帮我改压缩逻辑  "));
        assertEquals("链接对话", Memory.cleanTitle("https://example.com/a"));
        assertEquals("新对话", Memory.cleanTitle(null));
        assertTrue(Memory.cleanTitle("很长的一句话".repeat(10)).endsWith("…"), "过长要截断");
    }
}
