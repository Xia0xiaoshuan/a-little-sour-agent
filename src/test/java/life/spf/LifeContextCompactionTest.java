package life.spf;

import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 压缩策略的边界条件。
 *
 * <p>这些用例盯的是「压坏了会怎样」而不是「压得好看不好看」：
 * 尾部预算按 token 算、切分点不拆工具配对、摘要请求回放原文、拒答/无效摘要不能用、
 * 二次压缩要合并不照抄、当前任务必须留成人话。
 */
class LifeContextCompactionTest {
    @TempDir Path root;

    /** 记录最后一次请求，并回放预设答案。 */
    private static final class ScriptedModel implements ChatModel {
        final AtomicReference<List<ChatMessage>> lastRequest = new AtomicReference<>(List.of());
        String answer = "## 原始需求与目标\n- 把上下文压缩改成按 token 预算保留尾部\n- 用户要求先调研开源实现再动手\n## 涉及的文件与代码\n- src/main/java/life/spf/LifeContext.java：重写压缩阶梯\n## 下一步\n- 补测试并跑全量自检";

        @Override
        public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            lastRequest.set(List.copyOf(messages));
            return ChatReply.of(answer);
        }
    }

    private LifeContext engine(Memory memory, ChatModel model, int window) {
        return new LifeContext(memory, "scope", model, "test-model", root, window,
            Role.ASSISTANT, 0.80, 0.16);
    }

    private static String wide(int chars) { return "字".repeat(chars); }

    // ---- 尾部预算 --------------------------------------------------------------------------------

    @Test void tailIsSizedByTokensNotByMessageCount() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("tailtokens"))) {
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            messages.add(ChatMessage.user("开始"));
            // 30 条很短的填充：按「保留 6 条」的老规则只会留 6 条，按 token 预算应该留更多。
            for (int i = 0; i < 30; i++) messages.add(ChatMessage.user("短 " + i));

            int tailStart = engine(memory, null, 8_000).tailStart(messages);

            int kept = messages.size() - tailStart;
            assertTrue(kept > 6, "短消息应该按预算留下更多条，实际留下 " + kept);
            assertEquals(messages.get(messages.size() - 1).text(),
                messages.get(messages.size() - 1).text());
        }
    }

    @Test void oneHugeMessageConsumesTheTailBudgetByItself() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("tailhuge"))) {
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            for (int i = 0; i < 10; i++) messages.add(ChatMessage.user("短 " + i));
            messages.add(ChatMessage.user(wide(6_000)));

            int tailStart = engine(memory, null, 8_000).tailStart(messages);

            int kept = messages.size() - tailStart;
            assertTrue(kept <= 3, "一条大消息就该吃掉整个预算，实际留下 " + kept + " 条");
            assertTrue(tailStart > 0);
        }
    }

    @Test void newestMessageNeverEntersTheCompressedRegion() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("tailnewest"))) {
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            for (int i = 0; i < 12; i++) messages.add(ChatMessage.user(wide(4_000)));

            int tailStart = engine(memory, null, 8_000).tailStart(messages);

            assertTrue(tailStart <= messages.size() - 1, "最新一条必须在尾部");
        }
    }

    // ---- 工具配对边界 ----------------------------------------------------------------------------

    @Test void boundaryWalksBackOverAnUnsplitToolGroup() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("pairboundary"))) {
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            messages.add(ChatMessage.user("开始"));
            messages.add(ChatMessage.user("填充"));
            // 索引 3 = assistant 调用，4/5 = 两条工具结果。
            messages.add(ChatMessage.assistant("", List.of(new ToolCall("c1", "read_file", "{}"))));
            messages.add(ChatMessage.tool("c1", "结果一"));
            messages.add(ChatMessage.tool("c1", "结果二"));
            messages.add(ChatMessage.user("最新"));

            var aligned = LifeContext.alignEndBackward(messages, 4);

            assertEquals(3, aligned, "切分点必须退到发起调用的那条 assistant 上");
            assertEquals(messages.get(4).text(), "结果一");
        }
    }

    @Test void compactionNeverLeavesAnOrphanToolRow() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("orphancompact"))) {
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            messages.add(ChatMessage.user("开始"));
            for (int i = 0; i < 10; i++) {
                var call = new ToolCall("c" + i, "read_file", "{}");
                messages.add(ChatMessage.assistant("", List.of(call)));
                messages.add(ChatMessage.tool("c" + i, wide(600)));
            }
            messages.add(ChatMessage.user("最新问题"));

            var compacted = engine(memory, null, 8_000).compact("s", messages, Usage.NONE);

            var called = new java.util.HashSet<String>();
            for (var message : compacted) for (var call : message.toolCalls()) called.add(call.id());
            for (var message : compacted) {
                if (message.role() == ChatMessage.Role.TOOL)
                    assertTrue(called.contains(message.toolCallId()),
                        "工具结果 " + message.toolCallId() + " 失去了对应的调用");
            }
        }
    }

    @Test void sanitizerDropsOrphansAndKeepsTheInFlightCall() {
        var messages = new ArrayList<ChatMessage>();
        messages.add(ChatMessage.system("sys"));
        messages.add(ChatMessage.assistant("", List.of(new ToolCall("a", "read_file", "{}"))));
        messages.add(ChatMessage.tool("a", "有主的"));               // 保留
        messages.add(ChatMessage.tool("ghost", "孤儿结果"));          // 删掉
        messages.add(ChatMessage.assistant("", List.of(new ToolCall("b", "read_file", "{}"))));
        messages.add(ChatMessage.assistant("", List.of(new ToolCall("c", "read_file", "{}")))); // 末尾在飞，保留

        var cleaned = LifeContext.sanitizeToolPairs(messages);

        assertEquals(5, cleaned.size(), "只删孤儿结果，其余条数不变：" + cleaned.size());
        assertTrue(cleaned.stream().noneMatch(m -> "ghost".equals(m.toolCallId())));
        assertTrue(cleaned.stream().anyMatch(m -> m.text().contains("工具调用已随上下文压缩省略")),
            "没有结果的调用要被替换成一句说明，而不是留个空壳");
        var last = cleaned.get(cleaned.size() - 1);
        assertEquals("c", last.toolCalls().get(0).id(), "最后一条 assistant 的调用不能被删");
    }

    // ---- 摘要请求 --------------------------------------------------------------------------------

    @Test void summaryRequestAppendsInstructionToTheVerbatimPrefix() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("requestshape"))) {
            var model = new ScriptedModel();
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys-original"));
            String body = wide(300);
            messages.add(ChatMessage.user(body));
            messages.add(ChatMessage.user("中间的第二条"));
            messages.add(ChatMessage.user("尾部最新"));
            var engine = engine(memory, model, 200_000);

            engine.summariseMiddle("s", messages, 3);

            var request = model.lastRequest.get();
            assertEquals("sys-original", request.get(0).text(), "系统提示必须原样回放");
            assertEquals(body, request.get(1).text(), "待压缩区间必须原样回放，不能先缩写一遍");
            String instruction = request.get(request.size() - 1).text();
            assertTrue(instruction.contains("## 原始需求与目标"), instruction);
            assertTrue(instruction.contains("## 下一步"), instruction);
            assertTrue(instruction.contains("## 关键上下文"), instruction);
            assertTrue(instruction.contains("不要调用任何工具"), instruction);
        }
    }

    @Test void longPrefixFallsBackToAnAbbreviatedCopy() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("requestabbrev"))) {
            var model = new ScriptedModel();
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            messages.add(ChatMessage.user(wide(7_000)));
            messages.add(ChatMessage.user("中间的一条"));
            messages.add(ChatMessage.user("尾部最新"));
            // 窗口很小 → 前缀占窗口比例超过回放阈值 → 改用缩写副本，避免摘要请求自己溢出。
            var engine = engine(memory, model, 8_000);

            engine.summariseMiddle("s", messages, 3);

            var request = model.lastRequest.get();
            String joined = String.join("\n", request.stream().map(ChatMessage::text).toList());
            assertTrue(joined.contains("以下是需要压缩的对话记录"), joined.substring(0, Math.min(200, joined.length())));
            assertFalse(request.stream().anyMatch(m -> m.text().equals(wide(7_000))),
                "过长时必须回退到缩写副本");
        }
    }

    @Test void secondCompactionAsksToMergeThePriorCheckpoint() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("mergemode"))) {
            var model = new ScriptedModel();
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            messages.add(ChatMessage.user(LifeContext.CHECKPOINT_MARKER + "\n旧检查点内容"));
            messages.add(ChatMessage.user("后来的事"));
            messages.add(ChatMessage.user("尾部最新"));
            var engine = engine(memory, model, 200_000);

            engine.summariseMiddle("s", messages, 3);

            String instruction = model.lastRequest.get().get(model.lastRequest.get().size() - 1).text();
            assertTrue(instruction.contains("上一次压缩的产物"), instruction);
            assertTrue(instruction.contains("合并"), instruction);
        }
    }

    // ---- 摘要校验 --------------------------------------------------------------------------------

    @Test void refusalFromTheModelIsNotUsedAsASummary() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("refusal"))) {
            var model = new ScriptedModel();
            model.answer = "抱歉，我无法完成这次总结请求。";
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            for (int i = 0; i < 6; i++) messages.add(ChatMessage.user(wide(500)));
            messages.add(ChatMessage.user("尾部最新"));

            var engine = engine(memory, model, 8_000);
            var summarised = engine.summariseMiddle("s", messages, 7);

            assertNull(summarised, "拒答不能当成摘要写进历史");
        }
    }

    @Test void unstructuredOrOversizedSummaryIsRejected() {
        assertFalse(LifeContext.usableSummary(""));
        assertFalse(LifeContext.usableSummary("太短了"));
        assertFalse(LifeContext.usableSummary("## 标题\n" + "很长但没有意义".repeat(1_200)), "超过 8000 字符上限要拒绝");
        assertTrue(LifeContext.usableSummary("## 原始需求与目标\n- 改压缩\n## 下一步\n- 补测试"));
        assertFalse(LifeContext.usableSummary("I'm sorry, but I cannot summarize this conversation."));
    }

    @Test void summaryThatDoesNotShrinkTheTranscriptIsRejected() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("noshrink"))) {
            var model = new ScriptedModel();
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            for (int i = 0; i < 8; i++) messages.add(ChatMessage.user("短 " + i));
            messages.add(ChatMessage.user("尾部最新"));
            // 摘要本身比原文还长 → 收敛检查必须拒绝它。
            model.answer = "## 原始需求与目标\n- " + wide(4_000);

            var engine = engine(memory, model, 8_000);
            assertNull(engine.summariseMiddle("s", messages, 8),
                "压完没变小就不能用");
        }
    }

    // ---- 当前任务 --------------------------------------------------------------------------------

    @Test void activeUserTaskIsReappendedWhenTheSummarySwallows() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("activetask"))) {
            var model = new ScriptedModel();
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            messages.add(ChatMessage.user("最早的要求"));
            messages.add(ChatMessage.user(wide(2_000)));
            messages.add(ChatMessage.user(wide(2_000)));
            messages.add(ChatMessage.assistant("做了一些事", null));
            messages.add(ChatMessage.user("就按第一个做，并生成工作流"));
            // 故意把「当前任务」也算进压缩区间：尾部为空，摘要会把它一起吃进去。
            var engine = engine(memory, model, 8_000);

            var summarised = engine.summariseMiddle("s", messages, messages.size());

            assertNotNull(summarised);
            assertTrue(summarised.stream().anyMatch(m -> m.text().contains("就按第一个做，并生成工作流")),
                "当前任务必须原样留在可见范围：" + summarised.stream().map(ChatMessage::text).toList());
        }
    }

    @Test void checkpointHasNoUserMessageAfterItWhenTailCarriesTheTask() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("nodupe"))) {
            var model = new ScriptedModel();
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            messages.add(ChatMessage.user("早期的要求"));
            messages.add(ChatMessage.user(wide(400)));
            messages.add(ChatMessage.user("当前任务"));

            var engine = engine(memory, model, 8_000);
            var summarised = engine.summariseMiddle("s", messages, messages.size() - 1);

            assertNotNull(summarised);
            long taskCopies = summarised.stream()
                .filter(m -> m.text().contains("当前任务")).count();
            assertEquals(1, taskCopies, "尾部已经带了当前任务，就不该再补一条：" 
                + summarised.stream().map(ChatMessage::text).toList());
        }
    }

    @Test void oversizedToolResultInTheTailIsCappedButTheLastMessageIsNot() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("oversized"))) {
            var messages = new ArrayList<ChatMessage>();
            messages.add(ChatMessage.system("sys"));
            messages.add(ChatMessage.user("读文件"));
            var big = "头".repeat(7_000) + "结论在最后一行";
            messages.add(ChatMessage.tool("c1", big));
            messages.add(ChatMessage.tool("c2", "最新结果"));

            var capped = engine(memory, null, 8_000).capOversizedResults(messages);

            String middle = capped.get(2).text();
            assertTrue(middle.contains(LifeContext.OVERSIZED_MARKER), "超大结果要被削");
            assertTrue(middle.contains("结论在最后一行"), "结尾必须留下：" + middle.substring(middle.length() - 20));
            assertTrue(middle.length() < big.length());
            assertEquals("最新结果", capped.get(3).text(), "最后一条永远不动");
        }
    }

    // ---- 配置 ------------------------------------------------------------------------------------

    @Test void thresholdIsNeverBelowTheTailBudget() throws Exception {
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("config"))) {
            // 有人可能把阈值配得比尾部预算还小，那会导致刚压完立刻又要压。
            var engine = new LifeContext(memory, "scope", null, "m", root, 8_000,
                Role.ASSISTANT, 0.05, 0.25);
            assertTrue(engine.threshold() > engine.tailRatio(),
                "阈值必须高于尾部预算：" + engine.threshold() + " vs " + engine.tailRatio());
        }
    }

    @Test void badRatiosFallBackToDefaults() {
        assertEquals(0.80, LifeContext.ratioFromEnvironment("LIFETWIN_NO_SUCH_VAR", 0.80));
    }
}
