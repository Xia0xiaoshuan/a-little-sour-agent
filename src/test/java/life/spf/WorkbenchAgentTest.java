package life.spf;

import life.spf.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Proves the browser contract end to end over real HTTP: the agent path streams step/tool/approval
 * events, a CONFIRM-tier tool parks until the page answers, and the answer arrives only afterwards.
 */
class WorkbenchAgentTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Implements both contracts, which is what flips the workbench onto the agent loop. */
    private static class BridgeModel implements Workbench.ChatModel, ChatModel {
        private final Deque<ChatReply> replies = new ArrayDeque<>();
        final AtomicInteger calls = new AtomicInteger();

        BridgeModel then(ChatReply reply) { replies.add(reply); return this; }

        @Override
        public String answer(String id, String evidence, String question) {
            return "{\"title\":\"摘要\",\"summary\":\"摘要\"}";
        }

        @Override
        public ChatReply chat(String id, List<ChatMessage> messages, List<ToolSchema> tools) {
            calls.incrementAndGet();
            if (replies.isEmpty()) return ChatReply.of("（脚本结束）");
            return replies.poll();
        }
    }

    private static ChatReply toolCall(String command) {
        return new ChatReply("", List.of(new ToolCall("c1", "run_command",
            "{\"command\":\"" + command + "\"}")), new Usage(50, 5), false);
    }

    private record Stream(BufferedReader reader, HttpResponse<java.io.InputStream> response) { }

    private HttpResponse<java.io.InputStream> openChat(String url, String message) throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        var request = HttpRequest.newBuilder(URI.create(url + "/api/chat"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/x-ndjson")
            .header("Origin", url)
            .timeout(Duration.ofSeconds(60))
            .POST(HttpRequest.BodyPublishers.ofString(
                "{\"model\":\"deepseek-v4-flash\",\"message\":" + JSON.writeValueAsString(message)
                    + ",\"session\":\"@workbench\"}"))
            .build();
        return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    private String nextLine(BufferedReader reader) throws Exception {
        for (String line; (line = reader.readLine()) != null; )
            if (!line.isBlank()) return line;
        return null;
    }

    private void postApproval(String url, String id, boolean approve) throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        var request = HttpRequest.newBuilder(URI.create(url + "/api/approvals/" + id))
            .header("Content-Type", "application/json")
            .header("Origin", url)
            .POST(HttpRequest.BodyPublishers.ofString("{\"approve\":" + approve + "}"))
            .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"resolved\":true"), response.body());
    }

    private HttpResponse<String> steer(String url, String session, String message) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url + "/api/chat/steer"))
            .header("Content-Type", "application/json")
            .header("Origin", url)
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                Map.of("session", session, "message", message))))
            .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test void steeringDuringAReplyReplacesItAndPersistsTheUserInput(@TempDir Path root) throws Exception {
        Path project = Files.createDirectories(root.resolve("project"));
        Path assets = Files.createDirectories(root.resolve("dist"));
        Files.writeString(assets.resolve("index.html"), "<html><body>ok</body></html>");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var model = new BridgeModel() {
            @Override public ChatReply chat(String id, List<ChatMessage> messages, List<ToolSchema> tools) {
                if (calls.incrementAndGet() == 1) {
                    ModelOutput.emit("旧回复");
                    entered.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("未收到补充消息");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    return ChatReply.of("旧回复");
                }
                return ChatReply.of("收到：" + messages.getLast().text());
            }
        };
        try (var web = new Workbench(root.resolve("db"), project, assets, 0, model)) {
            String url = "http://127.0.0.1:" + web.port();
            assertEquals(409, steer(url, "@workbench", "还没开始").statusCode());
            var response = openChat(url, "开始");
            var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
            String steeringId;
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                assertEquals(409, steer(url, "@other", "不属于当前会话").statusCode());
                assertEquals(400, steer(url, "@workbench", " ").statusCode());
                var submitted = steer(url, "@workbench", "改用中文");
                assertEquals(200, submitted.statusCode(), submitted.body());
                steeringId = JSON.readTree(submitted.body()).path("id").asText();
                assertFalse(steeringId.isBlank());
            } finally {
                release.countDown();
            }
            boolean reset = false;
            boolean applied = false;
            String answer = null;
            for (String line; (line = nextLine(reader)) != null; ) {
                var event = JSON.readTree(line);
                if (event.path("resetDelta").asBoolean()) reset = true;
                if (event.has("steering")) {
                    assertTrue(reset);
                    assertEquals(steeringId, event.at("/steering/0/id").asText());
                    assertEquals("改用中文", event.at("/steering/0/message").asText());
                    applied = true;
                }
                if (event.has("result")) answer = event.at("/result/answer").asText();
            }
            assertTrue(applied);
            assertEquals("收到：改用中文", answer);
            assertEquals(409, steer(url, "@workbench", "已经结束").statusCode());
            var state = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create(url + "/api/chats/@workbench")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, state.statusCode(), state.body());
            var messages = JSON.readTree(state.body()).path("messages");
            assertEquals(3, messages.size(), state.body());
            assertEquals("user", messages.get(1).path("role").asText());
            assertEquals("改用中文", messages.get(1).path("content").asText());
            assertEquals("收到：改用中文", messages.get(2).path("content").asText());
        }
    }

    @Test void confirmToolParksForTheBrowserThenRunsWhenApproved(@TempDir Path root) throws Exception {
        Path project = Files.createDirectories(root.resolve("project"));
        Path assets = Files.createDirectories(root.resolve("dist"));
        Files.writeString(assets.resolve("index.html"), "<html><body>ok</body></html>");
        var model = new BridgeModel() {
            @Override public ChatReply chat(String id, List<ChatMessage> messages, List<ToolSchema> tools) {
                if (calls.incrementAndGet() == 1) return toolCall("echo approval-ran");
                assertEquals(ChatMessage.Role.TOOL, messages.get(messages.size() - 2).role());
                assertEquals(ChatMessage.user("请报告结果"), messages.getLast());
                return ChatReply.of("命令已完成");
            }
        };

        try (var web = new Workbench(root.resolve("db"), project, assets, 0, model)) {
            String url = "http://127.0.0.1:" + web.port();
            var response = openChat(url, "跑个 echo");
            assertEquals(200, response.statusCode());

            var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
            String approvalLine = null;
            String approvalId = null;
            for (String line; (line = nextLine(reader)) != null; ) {
                var event = JSON.readTree(line);
                if (event.has("approval")) {
                    approvalLine = line;
                    approvalId = event.at("/approval/id").asText();
                    assertEquals("run_command", event.at("/approval/tool").asText());
                    assertFalse(event.at("/approval/reason").asText().isBlank());
                    break;
                }
            }
            assertNotNull(approvalLine, "必须先收到审批事件，而不是直接执行");

            assertEquals(200, steer(url, "@workbench", "请报告结果").statusCode());
            postApproval(url, approvalId, true);

            String answer = null;
            boolean sawTool = false;
            for (String line; (line = nextLine(reader)) != null; ) {
                var event = JSON.readTree(line);
                if (event.has("tool")) {
                    sawTool = true;
                    assertEquals("run_command", event.at("/tool/name").asText());
                    assertEquals("CONFIRM", event.at("/tool/risk").asText());
                    assertTrue(event.at("/tool/result").asText().contains("approval-ran"),
                        event.at("/tool/result").asText());
                }
                if (event.has("result")) {
                    answer = event.at("/result/answer").asText();
                    break;
                }
            }
            assertTrue(sawTool, "必须收到工具活动事件");
            assertEquals("命令已完成", answer);
        }
    }

    @Test void refusingTheCardStopsTheTool(@TempDir Path root) throws Exception {
        Path project = Files.createDirectories(root.resolve("project"));
        Path assets = Files.createDirectories(root.resolve("dist"));
        Files.writeString(assets.resolve("index.html"), "<html><body>ok</body></html>");
        var model = new BridgeModel()
            .then(toolCall("echo must-not-run"))
            .then(ChatReply.of("好的，没有执行"));

        try (var web = new Workbench(root.resolve("db"), project, assets, 0, model)) {
            String url = "http://127.0.0.1:" + web.port();
            var response = openChat(url, "跑个 echo");
            var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));

            String approvalId = null;
            for (String line; (line = nextLine(reader)) != null; ) {
                var event = JSON.readTree(line);
                if (event.has("approval")) { approvalId = event.at("/approval/id").asText(); break; }
            }
            assertNotNull(approvalId);

            postApproval(url, approvalId, false);

            String toolResult = null;
            for (String line; (line = nextLine(reader)) != null; ) {
                var event = JSON.readTree(line);
                if (event.has("tool")) toolResult = event.at("/tool/result").asText();
                if (event.has("result")) break;
            }
            assertNotNull(toolResult);
            assertTrue(toolResult.contains("用户拒绝"), toolResult);
            assertFalse(toolResult.contains("exit=0"), "被拒绝时不得真的执行：" + toolResult);
        }
    }

    @Test void autoToolsRunWithoutAskingAndHistoryIsReadableAfterwards(@TempDir Path root) throws Exception {
        Path project = Files.createDirectories(root.resolve("project"));
        Files.writeString(project.resolve("notes.md"), "入口是 src/main.ts\n");
        Path assets = Files.createDirectories(root.resolve("dist"));
        Files.writeString(assets.resolve("index.html"), "<html><body>ok</body></html>");
        var model = new BridgeModel()
            .then(new ChatReply("", List.of(new ToolCall("c1", "read_file",
                "{\"path\":\"notes.md\"}")), new Usage(50, 5), false))
            .then(ChatReply.of("入口文件是 src/main.ts"));

        try (var web = new Workbench(root.resolve("db"), project, assets, 0, model)) {
            String url = "http://127.0.0.1:" + web.port();
            var response = openChat(url, "看看 notes.md");
            var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));

            boolean sawRead = false;
            for (String line; (line = nextLine(reader)) != null; ) {
                var event = JSON.readTree(line);
                assertFalse(event.has("approval"), "只读工具不应请求确认");
                if (event.has("tool")) {
                    sawRead = true;
                    assertEquals("AUTO", event.at("/tool/risk").asText());
                }
                if (event.has("result")) {
                    assertEquals("入口文件是 src/main.ts", event.at("/result/answer").asText());
                    break;
                }
            }
            assertTrue(sawRead, "必须收到只读工具的活动事件");

            // The transcript the agent wrote must be what the sidebar reads back.
            var client = HttpClient.newHttpClient();
            var state = client.send(HttpRequest.newBuilder(
                    URI.create(url + "/api/chats/@workbench")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, state.statusCode(), state.body());
            var messages = JSON.readTree(state.body()).path("messages");
            assertTrue(messages.size() >= 2, state.body());
            assertTrue(state.body().contains("看看 notes.md"), state.body());
            assertTrue(state.body().contains("入口文件是 src/main.ts"), state.body());

            // 界面靠这个字段提醒"该开新对话了"，所以它必须一直在。
            var overview = JSON.readTree(state.body());
            assertTrue(overview.has("contextPercent"), state.body());
            int percent = overview.path("contextPercent").asInt(-1);
            assertTrue(percent >= 0 && percent <= 100, "上下文占比应在 0–100：" + percent);
        }
    }
}
