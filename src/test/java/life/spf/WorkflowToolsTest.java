package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Workflows are declarative step lists; the gate and the role still decide what may actually run. */
class WorkflowToolsTest {
    @TempDir Path project;

    private final List<String> ran = new ArrayList<>();

    private ToolRegistry registry() {
        var registry = new ToolRegistry();
        registry.add(ToolSpec.of("read_file").description("读文件").risk(ToolSpec.Risk.AUTO)
            .handler(arguments -> { ran.add("read_file:" + arguments); return "file-content"; }).build());
        registry.add(ToolSpec.of("write_file").description("写文件").risk(ToolSpec.Risk.CONFIRM)
            .handler(arguments -> { ran.add("write_file:" + arguments); return "written"; }).build());
        return registry;
    }

    private Path spec(String file, String json) throws Exception {
        Path dir = project.resolve("workflows");
        Files.createDirectories(dir);
        Path path = dir.resolve(file);
        Files.writeString(path, json);
        return path;
    }

    private WorkflowTools tools(ToolRegistry registry, Gate.Confirmer confirmer, Role role)
            throws Exception {
        return new WorkflowTools(project, registry, new Gate(confirmer), role);
    }

    @Test void listsSpecsAndFlagsMissingTools() throws Exception {
        spec("inspect.json", """
            {"name":"inspect","description":"看一眼代码","steps":[
              {"tool":"read_file","arguments":"src/A.java","rationale":"读入口"}]}
            """);
        spec("broken.json", """
            {"name":"broken","steps":[{"tool":"not_a_tool","arguments":"x","rationale":"不存在"}]}
            """);
        var registry = registry();
        var target = new ToolRegistry();
        tools(registry, Gate.ALLOW_ALL, Role.ASSISTANT).registerInto(target);

        String listing = target.find("workflow_list").orElseThrow().execute("{}");

        assertTrue(listing.contains("inspect"), listing);
        assertTrue(listing.contains("［可运行］"), listing);
        assertTrue(listing.contains("broken"), listing);
        assertTrue(listing.contains("缺少工具"), listing);
        assertTrue(listing.contains("not_a_tool"), listing);
    }

    @Test void runsStepsInOrder() throws Exception {
        spec("two-step.json", """
            {"name":"two-step","steps":[
              {"tool":"read_file","arguments":"a.txt","rationale":"先读"},
              {"tool":"write_file","arguments":"b.txt|hi","rationale":"再写"}]}
            """);
        var registry = registry();
        var target = new ToolRegistry();
        tools(registry, Gate.ALLOW_ALL, Role.CODER).registerInto(target);

        String report = target.find("workflow_run").orElseThrow().execute("{\"name\":\"two-step\"}");

        assertEquals(List.of("read_file:a.txt", "write_file:b.txt|hi"), ran, "必须按声明顺序执行");
        assertTrue(report.contains("全部 2 步完成"), report);
        assertTrue(report.contains("先读"), report);
    }

    @Test void aConfirmStepStillNeedsApproval() throws Exception {
        spec("write-only.json", """
            {"name":"write-only","steps":[{"tool":"write_file","arguments":"x.txt|y","rationale":"写"}]}
            """);
        var registry = registry();
        var target = new ToolRegistry();
        tools(registry, Gate.DENY_ALL, Role.CODER).registerInto(target);

        String report = target.find("workflow_run").orElseThrow().execute("{\"name\":\"write-only\"}");

        assertTrue(ran.isEmpty(), "未获批准时不得执行写工具");
        assertTrue(report.contains("用户拒绝"), report);
    }

    @Test void aRoleRestrictedWorkflowIsRefused() throws Exception {
        spec("coder-only.json", """
            {"name":"coder-only","roles":["coder"],"steps":[
              {"tool":"read_file","arguments":"a.txt","rationale":"读"}]}
            """);
        var registry = registry();
        var target = new ToolRegistry();
        tools(registry, Gate.ALLOW_ALL, Role.RESEARCHER).registerInto(target);

        var failure = assertThrows(IllegalArgumentException.class,
            () -> target.find("workflow_run").orElseThrow().execute("{\"name\":\"coder-only\"}"));
        assertTrue(failure.getMessage().contains("限定角色"), failure.getMessage());
        assertTrue(ran.isEmpty());
    }

    @Test void aStepTheRoleCannotUseStopsTheRun() throws Exception {
        spec("mixed.json", """
            {"name":"mixed","steps":[
              {"tool":"read_file","arguments":"a.txt","rationale":"读"},
              {"tool":"write_file","arguments":"b.txt|x","rationale":"写"}]}
            """);
        var registry = registry();
        var target = new ToolRegistry();
        // researcher may not write, and its allow-list does not include write_file.
        tools(registry, Gate.ALLOW_ALL, Role.RESEARCHER).registerInto(target);

        String report = target.find("workflow_run").orElseThrow().execute("{\"name\":\"mixed\"}");

        assertEquals(List.of("read_file:a.txt"), ran, "第一步执行，第二步因角色缺工具而停止");
        assertTrue(report.contains("当前角色没有这个工具"), report);
    }

    @Test void unknownSpecNamesTheOptions() throws Exception {
        spec("only.json", """
            {"name":"only","steps":[{"tool":"read_file","arguments":"a","rationale":"r"}]}
            """);
        var target = new ToolRegistry();
        tools(registry(), Gate.ALLOW_ALL, Role.ASSISTANT).registerInto(target);

        var failure = assertThrows(IllegalArgumentException.class,
            () -> target.find("workflow_run").orElseThrow().execute("{\"name\":\"nope\"}"));
        assertTrue(failure.getMessage().contains("only"), failure.getMessage());
    }

    @Test void legacySpecsWithTriggersStillLoad() throws Exception {
        // The old format carried a `trigger` object; an unknown field must not break loading.
        spec("legacy.json", """
            {"name":"legacy","scenario":"group-ack","trigger":{"source":"qq-group","pattern":"x"},
             "steps":[{"tool":"read_file","arguments":"a","rationale":"r"}]}
            """);
        var registry = registry();
        var target = new ToolRegistry();
        tools(registry, Gate.ALLOW_ALL, Role.ASSISTANT).registerInto(target);

        String report = target.find("workflow_run").orElseThrow().execute("{\"name\":\"legacy\"}");

        assertTrue(report.contains("全部 1 步完成"), report);
    }

    @Test void aUtf8BomDoesNotHideTheWorkflow() throws Exception {
        // PowerShell 5.1 and Notepad write a BOM; a spec must still load (this was a real bug).
        spec("bom.json", "\uFEFF" + """
            {"name":"bom","steps":[{"tool":"read_file","arguments":"a","rationale":"r"}]}
            """);
        var registry = registry();
        var target = new ToolRegistry();
        tools(registry, Gate.ALLOW_ALL, Role.ASSISTANT).registerInto(target);

        String listing = target.find("workflow_list").orElseThrow().execute("{}");

        assertTrue(listing.contains("bom"), listing);
        assertTrue(listing.contains("［可运行］"), listing);
    }

    @Test void shorthandArgumentsAreWrappedForSingleParameterTools() throws Exception {
        // The natural thing a workflow author writes: the value, not a JSON envelope.
        var registry = new ToolRegistry();
        registry.add(ToolSpec.of("read_file").description("读文件").risk(ToolSpec.Risk.AUTO)
            .parameters(ToolSpec.objectSchema(List.of(
                ToolSpec.Param.required("path", "string", "路径"))))
            .handler(arguments -> { ran.add("read_file:" + arguments); return "content"; }).build());
        spec("shorthand.json", """
            {"name":"shorthand","steps":[
              {"tool":"read_file","arguments":"src/A.java","rationale":"裸值"}]}
            """);
        var target = new ToolRegistry();
        tools(registry, Gate.ALLOW_ALL, Role.ASSISTANT).registerInto(target);

        String report = target.find("workflow_run").orElseThrow().execute("{\"name\":\"shorthand\"}");

        assertTrue(report.contains("全部 1 步完成"), report);
        assertEquals(List.of("read_file:{\"path\":\"src/A.java\"}"), ran,
            "裸值应被包装成单参数对象");
    }

    @Test void anUnparsableFileIsReportedInsteadOfSilentlySkipped() throws Exception {
        spec("good.json", """
            {"name":"good","steps":[{"tool":"read_file","arguments":"a","rationale":"r"}]}
            """);
        spec("broken.json", "{ this is not json ");
        var registry = registry();
        var target = new ToolRegistry();
        tools(registry, Gate.ALLOW_ALL, Role.ASSISTANT).registerInto(target);

        String listing = target.find("workflow_list").orElseThrow().execute("{}");

        assertTrue(listing.contains("good"), listing);
        assertTrue(listing.contains("加载失败"), "坏文件必须被说出来：" + listing);
        assertTrue(listing.contains("broken.json"), listing);
    }

    @Test void aFileWithoutStepsIsAlsoReported() throws Exception {
        spec("empty.json", "{\"name\":\"empty\",\"steps\":[]}");
        var target = new ToolRegistry();
        tools(registry(), Gate.ALLOW_ALL, Role.ASSISTANT).registerInto(target);

        String listing = target.find("workflow_list").orElseThrow().execute("{}");

        assertTrue(listing.contains("没有可执行的 steps"), listing);
    }
}
