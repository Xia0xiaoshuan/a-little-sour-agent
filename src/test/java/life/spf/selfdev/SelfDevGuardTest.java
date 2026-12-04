package life.spf.selfdev;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 自改的执行器：改 → 编译 → 测试 → 独立分支提交，失败整份回滚。
 *
 * <p>注意这些用例改的都是 <b>extensions/</b> 下的文件。这不是凑合，而是新规则的直接结果：
 * 本体（src/、pom、启动脚本）对智能体一律只读，唯一能写的只有加装区。
 * 换成 src/ 会被护栏在动手之前拦下——见 {@link SelfGuardTest}。
 */
class SelfDevTest {
    @TempDir Path repo;

    /** 加装区里的一个沙箱文件，所有用例都在它身上改。 */
    private static final String SANDBOX = "extensions/sandbox/Target.java";

    /** Records every command and answers by substring, so no real Maven or git is needed. */
    private static final class FakeRunner implements SelfDev.Runner {
        final List<List<String>> commands = new ArrayList<>();
        final Map<String, SelfDev.Output> scripted = new LinkedHashMap<>();
        SelfDev.Output fallback = new SelfDev.Output(0, "");

        FakeRunner on(String fragment, int exit, String text) {
            scripted.put(fragment, new SelfDev.Output(exit, text));
            return this;
        }

        @Override
        public SelfDev.Output run(List<String> command) {
            commands.add(List.copyOf(command));
            String joined = String.join(" ", command);
            for (var entry : scripted.entrySet())
                if (joined.contains(entry.getKey())) return entry.getValue();
            return fallback;
        }

        boolean ranContaining(String fragment) {
            return commands.stream().anyMatch(c -> String.join(" ", c).contains(fragment));
        }

        List<String> commandContaining(String fragment) {
            return commands.stream().filter(c -> String.join(" ", c).contains(fragment))
                .findFirst().orElseThrow(() -> new AssertionError("没有执行包含 " + fragment + " 的命令"));
        }
    }

    private FakeRunner runner;

    @BeforeEach void setUp() throws Exception {
        runner = new FakeRunner()
            .on("--abbrev-ref", 0, "main")
            .on("--short", 0, "abc1234");
        Files.createDirectories(repo.resolve("extensions/sandbox"));
        Files.writeString(repo.resolve(SANDBOX), "class Target {\n    int a = 1;\n}\n");
    }

    private SelfDev selfDev() { return new SelfDev(repo, runner); }

    @Test void coreFilesAreRefusedBeforeAnythingIsWritten() throws Exception {
        Path gate = repo.resolve("src/main/java/life/spf/agent/Gate.java");
        Files.createDirectories(gate.getParent());
        Files.writeString(gate, "class Gate { }\n");

        var report = selfDev().apply(List.of(new SelfDev.Edit(
            "src/main/java/life/spf/agent/Gate.java", "class Gate { }",
            "class Gate { /* widened */ }")), "放宽限制");

        assertFalse(report.ok());
        assertEquals("护栏检查", report.stage());
        assertTrue(report.render().contains("本体"), report.render());
        assertTrue(report.render().contains("加装"), "要告诉它该怎么做：" + report.render());
        assertEquals("class Gate { }\n", Files.readString(gate), "被拒绝时不得改动文件");
        assertFalse(runner.ranContaining("compile"), "护栏拦截应在编译之前");
    }

    @Test void successfulEditCompilesTestsAndCommitsOnASelfBranch() throws Exception {
        var report = selfDev().apply(List.of(new SelfDev.Edit(
            SANDBOX, "int a = 1;", "int a = 2;")), "调整常量");

        assertTrue(report.ok(), report.render());
        assertTrue(Files.readString(repo.resolve(SANDBOX)).contains("int a = 2;"));
        assertTrue(runner.ranContaining("compile"), "必须编译");
        assertTrue(runner.ranContaining("test"), "必须跑测试");
        var checkout = runner.commandContaining("checkout -b");
        assertTrue(String.join(" ", checkout).contains("lifetwin/self-"), checkout.toString());
        assertTrue(runner.ranContaining("git add"), "必须只添加改动文件");
        assertTrue(runner.ranContaining("commit -m"), "必须提交");
        assertEquals("abc1234", report.commit());
        assertTrue(report.render().contains("等待你合并"), report.render());
    }

    @Test void compileFailureRollsTheFilesBack() throws Exception {
        runner.on("compile", 1, "[ERROR] cannot find symbol");
        String original = Files.readString(repo.resolve(SANDBOX));

        var report = selfDev().apply(List.of(new SelfDev.Edit(
            SANDBOX, "int a = 1;", "int a = broken(")), "写坏它");

        assertFalse(report.ok());
        assertEquals("编译", report.stage());
        assertEquals(original, Files.readString(repo.resolve(SANDBOX)), "编译失败必须完整回滚");
        assertFalse(runner.ranContaining("commit -m"), "红灯不得提交");
        assertTrue(report.render().contains("cannot find symbol"), report.render());
    }

    @Test void testFailureRollsTheFilesBack() throws Exception {
        runner.on(" test", 1, "Tests run: 42, Failures: 1");
        String original = Files.readString(repo.resolve(SANDBOX));

        var report = selfDev().apply(List.of(new SelfDev.Edit(
            SANDBOX, "int a = 1;", "int a = 2;")), "改坏行为");

        assertFalse(report.ok());
        assertEquals("测试", report.stage());
        assertEquals(original, Files.readString(repo.resolve(SANDBOX)));
        assertFalse(runner.ranContaining("commit -m"));
        assertTrue(report.render().contains("Failures: 1"), report.render());
    }

    @Test void aNewFileIsDeletedAgainWhenCompilationFails() throws Exception {
        runner.on("compile", 1, "[ERROR] bad");
        var report = selfDev().apply(List.of(new SelfDev.Edit(
            "extensions/sandbox/Brand New.java", "MISSING", "class BrandNew { }")), "新增文件");

        assertFalse(report.ok());
        assertFalse(Files.exists(repo.resolve("extensions/sandbox/Brand New.java")),
            "回滚必须删掉新建的文件");
    }

    @Test void ambiguousOriginalIsRejectedAndNothingChanges() throws Exception {
        Files.writeString(repo.resolve("extensions/sandbox/Dup.java"), "same\nsame\n");

        var report = selfDev().apply(List.of(new SelfDev.Edit(
            "extensions/sandbox/Dup.java", "same", "different")), "有歧义");

        assertFalse(report.ok());
        assertEquals("应用修改", report.stage());
        assertEquals("same\nsame\n", Files.readString(repo.resolve("extensions/sandbox/Dup.java")));
    }

    @Test void oneBatchCanTouchSeveralFilesAndIsVerifiedOnce() throws Exception {
        Files.writeString(repo.resolve("extensions/sandbox/Other.java"), "class Other { }\n");

        var report = selfDev().apply(List.of(
            new SelfDev.Edit(SANDBOX, "int a = 1;", "int a = 3;"),
            new SelfDev.Edit("extensions/sandbox/Other.java", "class Other { }", "class Other { int b; }")),
            "两处一起改");

        assertTrue(report.ok(), report.render());
        assertEquals(2, report.files().size());
        assertEquals(1, runner.commands.stream()
            .filter(c -> String.join(" ", c).contains("compile")).count(), "整批只编译一次");
    }

    @Test void autoMergeIsOffSoNothingLandsOnTheBaseBranch() throws Exception {
        selfDev().apply(List.of(new SelfDev.Edit(SANDBOX, "int a = 1;", "int a = 2;")), "x");
        assertFalse(runner.ranContaining("git merge"), "默认不得自动合并");
    }

    @Test void autoMergeSwitchesBackAndMergesWhenEnabled() throws Exception {
        SelfDev dev = selfDev().autoMerge(true);
        var report = dev.apply(List.of(new SelfDev.Edit(
            SANDBOX, "int a = 1;", "int a = 2;")), "x");

        assertTrue(report.ok(), report.render());
        assertTrue(runner.ranContaining("git merge"), "开启后应合并");
        assertTrue(runner.commandContaining("git checkout main").size() > 0);
    }

    @Test void pathsEscapingTheRepositoryAreRefused() {
        var report = selfDev().apply(List.of(new SelfDev.Edit(
            "../outside.txt", "x", "y")), "越界");

        assertFalse(report.ok());
        // 越界路径现在会被护栏的 ../ 规则先拦下（护栏检查），也可能落在路径校验，两种都算对
        assertTrue(Set.of("校验", "护栏检查").contains(report.stage()), report.stage());
    }

    @Test void 本体全都写不了加装区才能写() {
        // 本体的任何位置都不行——包括以前放行的普通工具类与文档
        assertTrue(SelfGuard.isProtected("src/main/java/life/spf/agent/Gate.java"));
        assertTrue(SelfGuard.isProtected("src/main/java/life/spf/selfdev/SelfGuard.java"));
        assertTrue(SelfGuard.isProtected("src/main/java/life/spf/Memory.java"));
        assertTrue(SelfGuard.isProtected("src/main/java/life/spf/tools/FsTools.java"));
        assertTrue(SelfGuard.isProtected("docs/开发计划.md"));
        assertTrue(SelfGuard.isProtected("pom.xml"));
        // 加装区可以
        assertFalse(SelfGuard.isProtected("workflows/morning-brief.json"));
        assertFalse(SelfGuard.isProtected("extensions/sandbox/Target.java"));
        assertFalse(SelfGuard.rules().isEmpty());
    }
}
