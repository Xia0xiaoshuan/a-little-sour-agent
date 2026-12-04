package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「自我改进」工作流必须是仓库里真实存在、能被加载、并且步骤都合法的。
 *
 * <p>它不是文档，是一个会被真跑的工作流：改完自己之后依次跑测试、构建、看改动、留记录。
 * 所以这里不验文字，验的是「workflow_list 能不能读出来且没有报错行」——
 * 一个 JSON 写错的工作流在界面上只会安静地不见，没人会注意到。
 */
class SelfImproveWorkflowTest {

    /** 仓库根目录：workflows/ 就在这里，工作台也是在这个目录上打开的。 */
    private static final Path REPO = Path.of(".").toAbsolutePath().normalize();

    private static ToolRegistry registryWithRunCommand() throws Exception {
        var tools = new ToolRegistry();
        var workspace = new life.spf.tools.Workspace(REPO, REPO.resolve(".lifetwin-test-trash"));
        new life.spf.tools.ShellTools(workspace).registerInto(tools);
        return tools;
    }

    @Test
    void 自我改进工作流能被加载且没有报错行() throws Exception {
        var tools = registryWithRunCommand();
        new WorkflowTools(REPO, tools, new Gate(Gate.DENY_ALL), Role.CODER).registerInto(tools);

        String listing = tools.find("workflow_list").orElseThrow().execute("{}");

        assertTrue(listing.contains("self-improve"), "工作流没被读到：" + listing);
        assertFalse(listing.contains("❌"), "工作流有问题：" + listing);
        assertFalse(listing.contains("都没能加载"), listing);
    }

    @Test
    void 工作流里每一条步骤都是有理由的验证动作() throws Exception {
        var spec = read(REPO.resolve("workflows/self-improve.json"));
        assertEquals("self-improve", spec.path("name").asText());
        assertEquals("coder", spec.path("roles").get(0).asText(), "它要写文件和跑命令，必须限定给 coder");
        var steps = spec.path("steps");
        assertEquals(4, steps.size(), "步骤数变了要同步改这个测试");
        for (var step : steps) {
            assertEquals("run_command", step.path("tool").asText());
            assertFalse(step.path("arguments").asText().isBlank(), "每条都要有具体命令");
            assertFalse(step.path("rationale").asText().isBlank(), "每条都要写清为什么跑它");
        }
        // 顺序有意义：先测试基线，再前端构建，最后才是查看改动
        assertEquals("mvn -o -B test", steps.get(0).path("arguments").asText());
        assertTrue(steps.get(1).path("arguments").asText().contains("workbench"));
        assertTrue(steps.get(2).path("arguments").asText().contains("git status"));
    }

    @Test
    void 别的角色能看到但会被告知不能跑() throws Exception {
        var tools = registryWithRunCommand();
        new WorkflowTools(REPO, tools, new Gate(Gate.DENY_ALL), Role.ASSISTANT).registerInto(tools);

        String listing = tools.find("workflow_list").orElseThrow().execute("{}");

        assertTrue(listing.contains("self-improve"), listing);
        assertTrue(listing.contains("限定角色") || listing.contains("不能"),
            "限定角色的工作流应当明确说明当前角色跑不了：" + listing);
    }

    private static tools.jackson.databind.JsonNode read(Path file) throws Exception {
        return new tools.jackson.databind.ObjectMapper().readTree(
            java.nio.file.Files.readString(file));
    }
}
