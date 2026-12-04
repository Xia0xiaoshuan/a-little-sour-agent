package life.spf;

import life.spf.agent.Gate;
import life.spf.agent.ToolRegistry;
import life.spf.selfdev.SelfGuard;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本体的边界：只读，只能往加装区加东西。
 *
 * <p>这条规则是「改了就不能用了」的代码化。上一版是黑名单（列了十类不许改），
 * 黑名单的毛病是"没想到的路径默认放行"——新加一个文件护栏就不认识了。
 * 现在反过来：只有 workflows/ 和 extensions/ 能写，其余全拒。
 */
class SelfGuardTest {

    @Test
    void 本体源码一律不许改() {
        for (String path : new String[]{
            "src/main/java/life/spf/agent/AgentLoop.java",
            "src/main/java/life/spf/agent/Gate.java",
            "src/main/java/life/spf/Memory.java",
            "src/main/java/life/spf/model/DeepSeek.java",
            "src/test/java/life/spf/FooTest.java",
            "pom.xml",
            "lifetwin.ps1",
            "workbench/src/main.ts",
            "README.md"}) {
            assertNotNull(SelfGuard.blockReason(path), "应当拒绝：" + path);
            assertTrue(SelfGuard.blockReason(path).contains("加装"),
                "拒绝时必须告诉它该怎么做：" + SelfGuard.blockReason(path));
        }
    }

    @Test
    void 加装区可以写() {
        for (String path : new String[]{
            "workflows/morning-brief.json",
            "workflows/self-improve.json",
            "extensions/.versions/workflows/a.json",
            "extensions/my-tools/whatever.txt",
            "./workflows/a.json",
            "WORKFLOWS/a.json",
            "workflows\\a.json"}) {
            assertNull(SelfGuard.blockReason(path), "应当允许：" + path);
            assertTrue(SelfGuard.isExtension(path), path);
        }
    }

    @Test
    void 即使在加装区也永远不许碰版本库与运行时目录() {
        assertNotNull(SelfGuard.blockReason("extensions/.git/config"));
        assertNotNull(SelfGuard.blockReason("workflows/.lifetwin/memory.mv.db"));
        assertNotNull(SelfGuard.blockReason("../outside.json"));
        assertNotNull(SelfGuard.blockReason("workflows/../../escape.json"));
    }

    @Test
    void 空路径被拒() {
        assertNotNull(SelfGuard.blockReason(""));
        assertNotNull(SelfGuard.blockReason(null));
        assertFalse(SelfGuard.isExtension(""));
    }

    @Test
    void 规则文本能直接给用户看() {
        var rules = String.join("\n", SelfGuard.rules());
        assertTrue(rules.contains("本体一律只读"), rules);
        assertTrue(rules.contains("workflows/"), rules);
        assertTrue(rules.contains("extensions/"), rules);
    }
}
