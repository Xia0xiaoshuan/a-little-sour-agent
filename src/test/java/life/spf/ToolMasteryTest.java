package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolSpec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真正落到 H2 里的掌握度表。
 *
 * <p>这一层必须单独测：{@link Gate} 那边的测试用的是内存版，只能证明判定逻辑对；
 * 这里的 SQL（MERGE + 子查询累加、清零、删除）才是真正会写坏数据的地方。
 */
class ToolMasteryTest {

    @TempDir Path data;

    private static ToolSpec tool(String name) {
        return ToolSpec.of(name).description(name).risk(ToolSpec.Risk.CONFIRM)
            .handler(arguments -> "ok").build();
    }

    @Test
    void 批准次数会累加并在阈值处判定为已掌握() throws Exception {
        try (var mastery = new ToolMastery(data, "scope-a", 3)) {
            var spec = tool("write_file");
            String scenario = Gate.scenario(spec, "{\"path\":\"a.txt\"}");

            assertFalse(mastery.mastered(scenario));
            mastery.recordApproval(scenario);
            mastery.recordApproval(scenario);
            assertEquals(2, mastery.approvals(scenario));
            assertFalse(mastery.mastered(scenario), "两次还不够阈值三次");
            mastery.recordApproval(scenario);
            assertTrue(mastery.mastered(scenario));
        }
    }

    @Test
    void 拒绝会把累计批准清零并记一次纠正() throws Exception {
        try (var mastery = new ToolMastery(data, "scope-a", 2)) {
            String scenario = Gate.scenario(tool("write_file"), "{\"path\":\"a.txt\"}");
            mastery.recordApproval(scenario);
            mastery.recordApproval(scenario);
            assertTrue(mastery.mastered(scenario));

            mastery.recordRefusal(scenario);
            assertEquals(0, mastery.approvals(scenario));
            assertFalse(mastery.mastered(scenario));

            var entry = mastery.entries().get(0);
            assertEquals(0, entry.approvals());
            assertEquals(1, entry.corrections());
            assertFalse(entry.mastered());
        }
    }

    @Test
    void 不同工作区互不影响() throws Exception {
        String scenario = Gate.scenario(tool("write_file"), "{\"path\":\"a.txt\"}");
        try (var a = new ToolMastery(data, "scope-a", 1);
             var b = new ToolMastery(data, "scope-b", 1)) {
            a.recordApproval(scenario);
            assertTrue(a.mastered(scenario));
            assertFalse(b.mastered(scenario), "另一个工作区不该继承信任");
            assertTrue(b.entries().isEmpty());
        }
    }

    @Test
    void 撤销之后重新回到未掌握且列表里不再出现() throws Exception {
        try (var mastery = new ToolMastery(data, "scope-a", 1)) {
            String scenario = Gate.scenario(tool("run_command"), "{\"command\":\"mvn -o -B test\"}");
            mastery.recordApproval(scenario);
            assertTrue(mastery.mastered(scenario));
            assertEquals(1, mastery.entries().size());

            assertTrue(mastery.revoke(scenario));
            assertFalse(mastery.mastered(scenario));
            assertTrue(mastery.entries().isEmpty());
            assertFalse(mastery.revoke(scenario), "再撤一次应当返回 false，说明确实已经没了");
        }
    }

    @Test
    void 列表能按工具归类并把参数原样带给界面() throws Exception {
        try (var mastery = new ToolMastery(data, "scope-a", 2)) {
            String scenario = Gate.scenario(tool("run_command"), "{\"command\":\"echo hi\"}");
            mastery.recordApproval(scenario);
            mastery.recordApproval(scenario);

            var entry = mastery.entries().get(0);
            assertEquals("run_command", entry.tool());
            assertTrue(entry.scenario().contains("echo hi"));
            assertEquals(2, entry.approvals());
            assertTrue(entry.mastered());
        }
    }

    @Test
    void 阈值小于一直接拒绝构造() {
        assertThrows(IllegalArgumentException.class, () -> new ToolMastery(data, "s", 0));
    }
}
