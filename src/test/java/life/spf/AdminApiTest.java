package life.spf;

import life.spf.agent.Gate;
import life.spf.model.ChatReply;
import life.spf.model.ChatMessage;
import life.spf.model.ChatModel;
import life.spf.model.ToolSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 界面上能做的一切管理动作，都必须在这层成立并且持久化。 */
class AdminApiTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path data;
    @TempDir Path workspace;

    private static final ChatModel QUIET = (model, messages, tools) -> ChatReply.of("ok");

    private interface Body { String json(); }

    private AdminApi admin(LifeAgent agent) throws Exception {
        return new AdminApi(agent.memory(), agent.scope(), workspace, agent.scheduler(), agent.allTools());
    }

    @Test void agentsCanBeCreatedEditedAndResetFromTheApi() throws Exception {
        try (var agent = LifeAgent.open(data, workspace, QUIET, "m", Gate.ALLOW_ALL)) {
            var api = admin(agent);

            var before = JSON.writeValueAsString(api.read("agents"));
            assertTrue(before.contains("scout"), before);
            assertTrue(before.contains("\"builtin\":true"), before);

            api.write("agents", JSON.readTree("""
                {"action":"save","id":"doc-helper","name":"文档助手","purpose":"只写文档",
                 "role":"assistant","workflows":"inspect","readOnly":true}"""));
            var after = JSON.writeValueAsString(api.read("agents"));
            assertTrue(after.contains("doc-helper"), after);
            assertTrue(after.contains("\"readOnly\":true"), after);

            // 再改一次：不需要先 reset。
            api.write("agents", JSON.readTree("""
                {"action":"save","id":"doc-helper","name":"文档助手2","purpose":"改过",
                 "role":"coder","workflows":"*","readOnly":false}"""));
            var edited = JSON.writeValueAsString(api.read("agents"));
            assertTrue(edited.contains("文档助手2"), edited);
            assertTrue(edited.contains("\"role\":\"coder\""), edited);

            api.write("agents", JSON.readTree("{\"action\":\"reset\",\"id\":\"doc-helper\"}"));
            assertFalse(JSON.writeValueAsString(api.read("agents")).contains("doc-helper"));
        }
    }

    @Test void rolesExposeTheirToolSurface() throws Exception {
        try (var agent = LifeAgent.open(data, workspace, QUIET, "m", Gate.ALLOW_ALL)) {
            var api = admin(agent);
            var listing = JSON.writeValueAsString(api.read("roles"));
            assertTrue(listing.contains("researcher"), listing);
            assertTrue(listing.contains("researcher\"") || listing.contains("\"tools\""), listing);

            api.write("roles", JSON.readTree("""
                {"action":"save","id":"cleric","name":"文书","persona":"只写文档，不查外部",
                 "tools":["read_file","write_file"],"canDelegate":false,"maxSteps":12}"""));
            var saved = new RoleStore(agent.memory()).get("cleric").orElseThrow();
            assertEquals(List.of("read_file", "write_file"), saved.tools());
            assertEquals(12, saved.maxSteps());
            assertFalse(saved.canDelegate());
        }
    }

    /**
     * P-05 回归：同一个角色可以连着保存两次。
     *
     * <p>{@code roles.save(role, 0)} 把乐观锁的 expectedVersion 写死成 0，
     * 于是第二次保存必然抛 "Stale version"，再被 {@code Workbench} 映射成 503
     * 「本地服务处理失败」——角色编辑器实际上写一次就废。
     */
    @Test void savingTheSameRoleTwiceSucceedsAndBumpsTheVersion() throws Exception {
        try (var agent = LifeAgent.open(data, workspace, QUIET, "m", Gate.ALLOW_ALL)) {
            var api = admin(agent);
            var store = new RoleStore(agent.memory());

            api.write("roles", JSON.readTree("""
                {"action":"save","id":"cleric","name":"文书","persona":"只写文档",
                 "tools":["read_file"],"canDelegate":false,"maxSteps":12}"""));
            assertEquals(1, store.versionOf("cleric"));

            // 第二次保存同一个 id：必须成功，并且版本 +1（不能是「写一次就废」）。
            api.write("roles", JSON.readTree("""
                {"action":"save","id":"cleric","name":"文书","persona":"只写文档，不改代码",
                 "tools":["read_file","write_file"],"canDelegate":true,"maxSteps":20}"""));

            assertEquals(2, store.versionOf("cleric"), "第二次保存应当把版本推到 2");
            var saved = store.get("cleric").orElseThrow();
            assertEquals(List.of("read_file", "write_file"), saved.tools());
            assertEquals(20, saved.maxSteps());
            assertEquals(2, agent.memory().history(RoleStore.SCOPE, "role/cleric").size(),
                "两次保存要留两条修订");
        }
    }

    @Test void workflowsCanBeWrittenEditedAndDeleted() throws Exception {
        try (var agent = LifeAgent.open(data, workspace, QUIET, "m", Gate.ALLOW_ALL)) {
            var api = admin(agent);

            api.write("workflows", JSON.readTree("""
                {"action":"save","name":"检查清单","description":"看一眼项目",
                 "steps":[{"tool":"list_dir","arguments":"{}","rationale":"看结构"},
                          {"tool":"read_file","arguments":"README.md","rationale":"读自述"}]}"""));
            assertTrue(Files.isRegularFile(workspace.resolve("workflows/检查清单.json")));

            var listing = JSON.writeValueAsString(api.read("workflows"));
            assertTrue(listing.contains("检查清单"), listing);
            assertTrue(listing.contains("list_dir"), listing);

            // 改名/改步骤覆盖同一份文件。
            api.write("workflows", JSON.readTree("""
                {"action":"save","name":"检查清单","description":"改过",
                 "steps":[{"tool":"locate","arguments":"double","rationale":"搜关键词"}]}"""));
            var updated = JSON.writeValueAsString(api.read("workflows"));
            assertTrue(updated.contains("搜关键词"), updated);
            assertFalse(updated.contains("看结构"), updated);

            api.write("workflows", JSON.readTree("{\"action\":\"delete\",\"name\":\"检查清单\"}"));
            assertFalse(Files.exists(workspace.resolve("workflows/检查清单.json")));
        }
    }

    @Test void aWorkflowWithAnUnknownToolIsRejectedAtSaveTime() throws Exception {
        try (var agent = LifeAgent.open(data, workspace, QUIET, "m", Gate.ALLOW_ALL)) {
            var api = admin(agent);
            var failure = assertThrows(IllegalArgumentException.class, () -> api.write("workflows",
                JSON.readTree("""
                    {"action":"save","name":"坏的","steps":[{"tool":"teleport","arguments":"","rationale":""}]}""")));
            assertTrue(failure.getMessage().contains("不存在"), failure.getMessage());
            assertFalse(Files.exists(workspace.resolve("workflows/坏的.json")));
        }
    }

    @Test void schedulesAndLearnedAreVisible() throws Exception {
        try (var agent = LifeAgent.open(data, workspace, QUIET, "m", Gate.ALLOW_ALL)) {
            var api = admin(agent);

            assertNotNull(api.read("schedules"));
            String scope = agent.scope();
            new LearningLoop(agent.memory()).observe(scope, "记住：报告先给结论再给依据", "workbench");

            var learned = JSON.writeValueAsString(api.read("learned"));
            assertTrue(learned.contains("先给结论"), learned);

            var subject = JSON.readTree(learned).path(0).path("subject").asText();
            api.write("learned", JSON.readTree(
                "{\"action\":\"forget\",\"subject\":" + JSON.writeValueAsString(subject) + "}"));
            assertEquals(0, JSON.readTree(JSON.writeValueAsString(api.read("learned"))).size(),
                "撤销之后不应再出现");
        }
    }

    /**
     * 工作树的界面入口：能新建、能看到「做到哪、为什么停」、能把某一步记成完成。
     *
     * <p>关键是这些读写都落在数据目录里的运行记录上，不是内存里的对象——关掉工作台再打开，
     * 页面上看到的还是同一条运行。
     */
    @Test void taskTreeRunsAreVisibleAndAdvanceableFromTheApi() throws Exception {
        try (var agent = LifeAgent.open(data, workspace, QUIET, "m", Gate.ALLOW_ALL)) {
            var api = new AdminApi(agent.memory(), agent.scope(), workspace, agent.scheduler(),
                agent.allTools(), agent.masteryStore(), new life.spf.tree.RunStore(data));

            assertEquals("[]", JSON.writeValueAsString(api.read("runs")), "还没有运行时就该是空列表");

            api.write("runs", JSON.readTree("""
                {"action":"start","taskId":"brief-9","goal":"会前简报","steps":["收集材料","写简报"]}"""));
            var listing = JSON.writeValueAsString(api.read("runs"));
            assertTrue(listing.contains("brief-9"), listing);
            assertTrue(listing.contains("会前简报"), listing);
            assertTrue(listing.contains("收集材料"), listing);
            assertTrue(listing.contains("可执行"), "第一节点应当标为可执行：" + listing);

            api.write("runs", JSON.readTree("""
                {"action":"done","taskId":"brief-9","node":"n1","detail":"拿到 3 份材料"}"""));
            var detail = JSON.readTree(JSON.writeValueAsString(api.read("runs/brief-9")));
            assertEquals("DONE", detail.path("nodes").path(0).path("status").asText(),
                detail.toString());
            assertEquals("拿到 3 份材料", detail.path("nodes").path(0).path("result").asText(),
                "这一步的结果要留得住");
            assertEquals("EXECUTABLE", detail.path("nodes").path(1).path("status").asText(),
                "下一步应当被放行");
            assertTrue(detail.path("record").asText().contains("运行记录"), detail.path("record").asText());
            assertTrue(Files.isRegularFile(data.resolve("runs/brief-9.md")), "人读记录要落盘");
            assertTrue(Files.isRegularFile(data.resolve("trees/task.v1.json")), "树定义也要落盘");

            // 失败要能解释：界面上的「为什么停」就来自这里。
            api.write("runs", JSON.readTree("""
                {"action":"fail","taskId":"brief-9","node":"n2","detail":"模板没找到"}"""));
            var failed = JSON.writeValueAsString(api.read("runs/brief-9"));
            assertTrue(failed.contains("模板没找到"), failed);
            assertTrue(failed.contains("失败"), failed);

            // 重试之后又回到可推进的状态。
            api.write("runs", JSON.readTree("""
                {"action":"retry","taskId":"brief-9","node":"n2"}"""));
            assertEquals("EXECUTABLE",
                JSON.readTree(JSON.writeValueAsString(api.read("runs/brief-9"))).path("nodes").path(1)
                    .path("status").asText());
        }
    }

    @Test void overviewCountsEverything() throws Exception {        try (var agent = LifeAgent.open(data, workspace, QUIET, "m", Gate.ALLOW_ALL)) {
            var node = JSON.readTree(JSON.writeValueAsString(admin(agent).read("overview")));
            assertTrue(node.path("agents").asInt() >= 3);
            assertTrue(node.path("roles").asInt() >= 3);
            assertEquals(0, node.path("workflows").asInt());
            assertTrue(node.has("schedules"));
            assertTrue(node.has("learned"));
        }
    }
}
