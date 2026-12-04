package life.spf;

import life.spf.model.ChatMessage;
import life.spf.model.ChatReply;
import life.spf.model.ChatModel;
import life.spf.model.ToolSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工作台界面上的工作树：新建、查看、推进都走 {@code /api/admin/runs}。
 *
 * <p>这里验的是浏览器真的会用的那几条请求——界面加一个「工作树」页不需要新的后端，只需要这些
 * 端点真的能读写磁盘上的运行记录。前端因此可以只做展示，判断与落盘仍然在内核里。
 */
class WorkbenchRunsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path root;

    /** 同时实现两个契约，工作台才会切到智能体那条路（管理接口也才存在）。 */
    private static class BridgeModel implements Workbench.ChatModel, ChatModel {
        @Override
        public String answer(String id, String evidence, String question) {
            return "{\"title\":\"摘要\",\"summary\":\"摘要\"}";
        }

        @Override
        public ChatReply chat(String id, List<ChatMessage> messages, List<ToolSchema> tools) {
            return ChatReply.of("好");
        }
    }

    @Test void treeRunsCanBeStartedInspectedAndAdvancedOverHttp() throws Exception {
        Path assets = Files.createDirectory(root.resolve("assets"));
        Path project = Files.createDirectory(root.resolve("project"));
        Files.writeString(assets.resolve("index.html"), "Workbench");
        Path data = root.resolve("db");
        var client = HttpClient.newHttpClient();

        try (var web = new Workbench(data, project, assets, 0, new BridgeModel())) {
            String base = "http://127.0.0.1:" + web.port();
            var listing = HttpRequest.newBuilder(URI.create(base + "/api/admin/runs")).build();
            assertEquals("[]", client.send(listing, HttpResponse.BodyHandlers.ofString()).body(),
                "还没有运行时列表应当是空的，而不是报错");

            var post = HttpRequest.newBuilder(URI.create(base + "/api/admin/runs"))
                .header("Origin", base)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                    "action", "start",
                    "taskId", "brief-1",
                    "goal", "会前简报",
                    "steps", List.of("收集材料", "写简报")))))
                .build();
            var started = client.send(post, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, started.statusCode(), started.body());
            assertTrue(started.body().contains("brief-1"), started.body());
            assertTrue(Files.isRegularFile(data.resolve("runs/brief-1.md")), "人读记录要落盘");
            assertTrue(Files.isRegularFile(data.resolve("runs/brief-1.json")), "机器读记录也要落盘");

            var afterStart = client.send(listing, HttpResponse.BodyHandlers.ofString());
            assertTrue(afterStart.body().contains("收集材料"), afterStart.body());
            assertTrue(afterStart.body().contains("可执行"), afterStart.body());

            // 详情：带节点状态、尝试次数、结论和那份人读记录。
            var detail = client.send(HttpRequest.newBuilder(
                    URI.create(base + "/api/admin/runs/brief-1")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, detail.statusCode(), detail.body());
            assertTrue(detail.body().contains("运行记录"), detail.body());
            assertTrue(detail.body().contains("下一步"), "结论里要给出下一步：" + detail.body());

            // 记一步完成：界面上的「标记完成」按钮就是这一条请求。
            var done = HttpRequest.newBuilder(URI.create(base + "/api/admin/runs"))
                .header("Origin", base)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                    "action", "done", "taskId", "brief-1", "node", "n1", "detail", "拿到 3 份材料"))))
                .build();
            assertEquals(200, client.send(done, HttpResponse.BodyHandlers.ofString()).statusCode());

            var progressed = JSON.readTree(client.send(HttpRequest.newBuilder(
                    URI.create(base + "/api/admin/runs/brief-1")).build(),
                HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("DONE", progressed.path("nodes").path(0).path("status").asText(),
                progressed.toString());
            assertEquals("拿到 3 份材料", progressed.path("nodes").path(0).path("result").asText());
            assertEquals("EXECUTABLE", progressed.path("nodes").path(1).path("status").asText(),
                "下一步应当被放行");
        }
    }

    @Test void theWorkbenchCanDriveARunAndCancelSaysSoWhenNothingIsDriving() throws Exception {
        Path assets = Files.createDirectory(root.resolve("assets"));
        Path project = Files.createDirectory(root.resolve("project"));
        Files.writeString(assets.resolve("index.html"), "Workbench");
        Path data = root.resolve("db");
        var client = HttpClient.newHttpClient();

        try (var web = new Workbench(data, project, assets, 0, new BridgeModel())) {
            String base = "http://127.0.0.1:" + web.port();
            java.util.function.Function<Map<String, Object>, HttpRequest> post = body ->
                HttpRequest.newBuilder(URI.create(base + "/api/admin/runs"))
                    .header("Origin", base)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                    .build();

            assertEquals(200, client.send(post.apply(Map.of("action", "start", "taskId", "drive-1",
                "goal", "会前简报", "steps", List.of("收集材料", "写简报"))),
                HttpResponse.BodyHandlers.ofString()).statusCode());

            // 「让它自己往前推」就是这一条请求。用 --steps 建的树没给节点挂工具，
            // 所以驱动器推到第一步就停在「等你」——并且把原因写进记录（driveStop）。
            var driven = client.send(post.apply(Map.of("action", "drive", "taskId", "drive-1")),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, driven.statusCode(), driven.body());

            var detail = JSON.readTree(client.send(HttpRequest.newBuilder(
                    URI.create(base + "/api/admin/runs/drive-1")).build(),
                HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("WAITING_APPROVAL", detail.path("nodes").path(0).path("status").asText(),
                detail.toString());
            assertFalse(detail.path("driving").asBoolean(false), "推完就该松开租约");
            assertTrue(detail.path("driveStop").asText("").contains("等你"),
                "界面上要看得见「为什么停」：" + detail);
            assertTrue(detail.path("nodes").path(0).path("result").asText("").contains("标记完成"),
                "那一步的结论里要说得清人该做什么：" + detail);
            assertTrue(detail.path("driveHolder").asText("").contains("工作台"),
                "租约里要写清是哪个入口在推：" + detail);

            // 人做完这一步（界面上「标记完成」），再推一次就轮到下一步。
            assertEquals(200, client.send(post.apply(Map.of("action", "done", "taskId", "drive-1",
                "node", "n1", "detail", "拿到材料")), HttpResponse.BodyHandlers.ofString()).statusCode());
            client.send(post.apply(Map.of("action", "drive", "taskId", "drive-1")),
                HttpResponse.BodyHandlers.ofString());
            var next = JSON.readTree(client.send(HttpRequest.newBuilder(
                    URI.create(base + "/api/admin/runs/drive-1")).build(),
                HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("DONE", next.path("nodes").path(0).path("status").asText(), next.toString());
            assertEquals("WAITING_APPROVAL", next.path("nodes").path(1).path("status").asText(), next.toString());

            // 没有在驱动时叫停：说清「没什么可取消的」，而不是假装取消成功。
            var cancelled = client.send(post.apply(Map.of("action", "cancel", "taskId", "drive-1")),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(503, cancelled.statusCode(), cancelled.body());
            assertTrue(cancelled.body().contains("没有在驱动"), cancelled.body());
        }
    }

    @Test void aWriteToRunsFromAnotherOriginIsRefused() throws Exception {
        Path assets = Files.createDirectory(root.resolve("assets"));
        Path project = Files.createDirectory(root.resolve("project"));
        Files.writeString(assets.resolve("index.html"), "Workbench");
        var client = HttpClient.newHttpClient();
        try (var web = new Workbench(root.resolve("db"), project, assets, 0, new BridgeModel())) {
            String base = "http://127.0.0.1:" + web.port();
            var forged = HttpRequest.newBuilder(URI.create(base + "/api/admin/runs"))
                .header("Origin", "https://evil.example")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"start\",\"taskId\":\"x\","
                    + "\"goal\":\"g\",\"steps\":[\"a\"]}"))
                .build();
            assertEquals(403, client.send(forged, HttpResponse.BodyHandlers.discarding()).statusCode(),
                "运行记录的写入口和其他写端点守同一道 Origin 检查");
        }
    }
}
