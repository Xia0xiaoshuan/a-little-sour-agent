package life.spf;

import life.spf.agent.AgentLoop;
import life.spf.agent.ContextEngine;
import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.agent.Transcript;
import life.spf.model.ChatMessage;
import life.spf.model.ChatModel;
import life.spf.model.ChatReply;
import life.spf.model.ToolSchema;
import life.spf.model.Usage;

import tools.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 贴图：用户截图直接给模型看，不用先存成文件再读。
 *
 * <p>两个约束必须同时成立：模型这一轮真的收到了图；长期轨迹里只留一条文字标记。
 * 后者容易被忽略——一张截图几百 KB，写进轨迹之后每次请求都要重发，几轮就把上下文顶爆。
 */
class ChatImageTest {

    @TempDir Path root;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4};

    private static final class ScriptedModel implements ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();
        final List<List<ChatMessage>> requests = new ArrayList<>();

        ScriptedModel then(ChatReply reply) { replies.add(reply); return this; }

        @Override
        public ChatReply chat(String model, List<ChatMessage> messages, List<ToolSchema> tools) {
            requests.add(List.copyOf(messages));
            if (replies.isEmpty()) throw new IllegalStateException("模型脚本已耗尽");
            return replies.poll();
        }
    }

    // ---- 循环层：图进请求、不进轨迹 ----

    @Test
    void 图片会随本轮请求发给模型() throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("我看到截图了"));
        var loop = new AgentLoop(model, new ToolRegistry(), new Gate(Gate.DENY_ALL),
            Transcript.inMemory(), ContextEngine.of("sys"), AgentLoop.Config.defaults(), root);

        loop.run("s1", "m", "这个报错怎么办",
            List.of(new ChatMessage.Image("image/png", PNG)), new AgentLoop.Steering());

        var userMessage = model.requests.get(0).stream()
            .filter(m -> m.role() == ChatMessage.Role.USER).findFirst().orElseThrow();
        assertEquals(1, userMessage.images().size(), "本轮请求里应当有那张图");
        assertEquals("image/png", userMessage.images().get(0).mediaType());
        assertArrayEquals(PNG, userMessage.images().get(0).data());
        assertEquals("这个报错怎么办", userMessage.text());
    }

    @Test
    void 轨迹里只留文字标记不存图片字节() throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("好"));
        var transcript = Transcript.inMemory();
        var loop = new AgentLoop(model, new ToolRegistry(), new Gate(Gate.DENY_ALL),
            transcript, ContextEngine.of("sys"), AgentLoop.Config.defaults(), root);

        loop.run("s1", "m", "看图",
            List.of(new ChatMessage.Image("image/png", PNG)), new AgentLoop.Steering());

        var stored = transcript.history("s1", 10);
        var userStored = stored.stream()
            .filter(m -> m.role() == ChatMessage.Role.USER).findFirst().orElseThrow();
        assertTrue(userStored.text().contains("附了 1 张图片"), userStored.text());
        assertTrue(userStored.images().isEmpty(), "轨迹里不该留图片字节");
    }

    @Test
    void 只有图片没有文字也能发() throws Exception {
        var model = new ScriptedModel().then(ChatReply.of("收到"));
        var loop = new AgentLoop(model, new ToolRegistry(), new Gate(Gate.DENY_ALL),
            Transcript.inMemory(), ContextEngine.of("sys"), AgentLoop.Config.defaults(), root);

        var outcome = loop.run("s1", "m", "",
            List.of(new ChatMessage.Image("image/jpeg", PNG)), new AgentLoop.Steering());

        assertEquals("收到", outcome.text());
        var userMessage = model.requests.get(0).stream()
            .filter(m -> m.role() == ChatMessage.Role.USER).findFirst().orElseThrow();
        assertEquals(1, userMessage.images().size());
        assertFalse(userMessage.text().isBlank(), "要有一句兜底说明，不能给模型一条空消息");
    }

    @Test
    void 既没文字也没图片仍然报错() throws Exception {
        var loop = new AgentLoop(new ScriptedModel(), new ToolRegistry(), new Gate(Gate.DENY_ALL),
            Transcript.inMemory(), ContextEngine.of("sys"), AgentLoop.Config.defaults(), root);
        assertThrows(IllegalArgumentException.class,
            () -> loop.run("s1", "m", "", List.of(), new AgentLoop.Steering()));
    }

    // ---- 请求解析层：张数、大小、类型 ----

    private static ChatMessage.Image[] parse(String json) throws Exception {
        return Workbench.images(JSON.readTree(json)).toArray(new ChatMessage.Image[0]);
    }

    @Test
    void 正常图片被解析成字节() throws Exception {
        String body = """
            [{"mediaType":"image/png","data":"%s"}]
            """.formatted(Base64.getEncoder().encodeToString(PNG));
        var images = parse(body);
        assertEquals(1, images.length);
        assertEquals("image/png", images[0].mediaType());
        assertArrayEquals(PNG, images[0].data());
    }

    @Test
    void 没有图片字段时是空列表而不是报错() throws Exception {
        assertEquals(0, parse("null").length);
    }

    @Test
    void 超过四张被拒() throws Exception {
        String one = "{\"mediaType\":\"image/png\",\"data\":\"%s\"}"
            .formatted(Base64.getEncoder().encodeToString(PNG));
        String body = "[" + String.join(",", java.util.Collections.nCopies(5, one)) + "]";
        var failure = assertThrows(IllegalArgumentException.class, () -> parse(body));
        assertTrue(failure.getMessage().contains("最多"), failure.getMessage());
    }

    @Test
    void 不支持的格式被拒且提示可用格式() throws Exception {
        String body = "{\"mediaType\":\"image/tiff\",\"data\":\"%s\"}"
            .formatted(Base64.getEncoder().encodeToString(PNG));
        var failure = assertThrows(IllegalArgumentException.class,
            () -> parse("[{\"mediaType\":\"image/tiff\",\"data\":\"aGk=\"}]"));
        assertTrue(failure.getMessage().contains("PNG"), failure.getMessage());
    }

    @Test
    void 非base64内容被拒() {
        var failure = assertThrows(IllegalArgumentException.class,
            () -> parse("[{\"mediaType\":\"image/png\",\"data\":\"这不是base64\"}]"));
        assertTrue(failure.getMessage().contains("base64"), failure.getMessage());
    }

    @Test
    void 空内容与超限大小被拒() {
        assertThrows(IllegalArgumentException.class,
            () -> parse("[{\"mediaType\":\"image/png\",\"data\":\"\"}]"));

        // 长度粗筛那条分支：6MB 的 base64 一定超过 4MB 的图片上限
        String huge = "A".repeat(6 * 1024 * 1024);
        var failure = assertThrows(IllegalArgumentException.class,
            () -> parse("[{\"mediaType\":\"image/png\",\"data\":\"" + huge + "\"}]"));
        assertTrue(failure.getMessage().contains("MB"), failure.getMessage());
    }

    // ---- 模型不收图片时要说清楚 ----

    @Test
    void 认出模型明说读不了图的几种措辞() {
        assertTrue(WorkbenchAgent.looksLikeImageRefusal("我看不到这张图（图片显示为 Unsupported Image，无法"));
        assertTrue(WorkbenchAgent.looksLikeImageRefusal("抱歉，我无法读取图片内容。"));
        assertTrue(WorkbenchAgent.looksLikeImageRefusal("I'm sorry, but I cannot process images."));
        assertFalse(WorkbenchAgent.looksLikeImageRefusal("7391"));
        assertFalse(WorkbenchAgent.looksLikeImageRefusal("这张图里的编号是 7391。"));
        assertFalse(WorkbenchAgent.looksLikeImageRefusal(""));
    }

    @Test
    void 模型不收图片时会发出一条说明事件() throws Exception {
        Path project = root.resolve("project-unsupported");
        java.nio.file.Files.createDirectories(project);
        var model = new ScriptedModel()
            .then(ChatReply.of("我看不到这张图（图片显示为 Unsupported Image）"));
        var events = new ArrayList<java.util.Map<String, Object>>();

        // 存储 owner 由外面创建、由外面关：智能体与工作台共用同一个 owner（这就是 P-03 的修法）。
        try (var runtime = new LifeTwinRuntime(root.resolve("data-unsupported"));
             var agent = new WorkbenchAgent(root.resolve("data-unsupported"), project, model, "test-model", runtime)) {
            agent.reply("test-model", "看图", "s1", "assistant",
                List.of(new ChatMessage.Image("image/png", PNG)), events::add);
        }

        assertTrue(events.stream().anyMatch(e -> Boolean.TRUE.equals(e.get("imageUnsupported"))),
            "应当提示模型不支持读图，实际事件：" + events);
    }

    @Test
    void 没有图片时不会误报不支持() throws Exception {
        Path project = root.resolve("project-plain");
        java.nio.file.Files.createDirectories(project);
        var model = new ScriptedModel().then(ChatReply.of("正常回答"));
        var events = new ArrayList<java.util.Map<String, Object>>();

        try (var runtime = new LifeTwinRuntime(root.resolve("data-plain"));
             var agent = new WorkbenchAgent(root.resolve("data-plain"), project, model, "test-model", runtime)) {
            agent.reply("test-model", "问个问题", "s1", "assistant", events::add);
        }

        assertTrue(events.stream().noneMatch(e -> e.containsKey("imageUnsupported")), events.toString());
    }

    // ---- 工作台层：真的把图送进模型 ----

    @Test
    void 工作台把图片一路送到模型() throws Exception {
        Path project = root.resolve("project");
        java.nio.file.Files.createDirectories(project);
        var model = new ScriptedModel().then(ChatReply.of("图看到了"));

        try (var runtime = new LifeTwinRuntime(root.resolve("data"));
             var agent = new WorkbenchAgent(root.resolve("data"), project, model, "test-model", runtime)) {
            var reply = agent.reply("test-model", "看看这个", "s1", "assistant",
                List.of(new ChatMessage.Image("image/png", PNG)), payload -> { });
            assertEquals("图看到了", reply.answer());
        }

        var userMessage = model.requests.get(0).stream()
            .filter(m -> m.role() == ChatMessage.Role.USER).findFirst().orElseThrow();
        assertEquals(1, userMessage.images().size());
    }
}
