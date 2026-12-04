package life.spf.tools;

import life.spf.agent.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ShellToolsTest {
    @TempDir Path root;
    @TempDir Path trash;

    @Test void detectionPicksAShellThatActuallyStarts() {
        var shell = ShellTools.detect();
        assertNotNull(shell);
        assertTrue(shell.name().equals("bash") || shell.name().equals("pwsh")
            || shell.name().equals("powershell") || shell.name().equals("cmd"), shell.name());
    }

    @Test void runCommandCapturesOutputAndExitCode() throws Exception {
        var workspace = new Workspace(root, trash);
        var registry = new ToolRegistry();
        new ShellTools(workspace).registerInto(registry);

        String result = registry.find("run_command").orElseThrow()
            .execute("{\"command\":\"echo lifetwin-ok\"}");

        assertTrue(result.contains("exit=0"), result);
        assertTrue(result.contains("lifetwin-ok"), result);
    }

    @Test void nonZeroExitIsReportedNotThrown() throws Exception {
        var workspace = new Workspace(root, trash);
        var registry = new ToolRegistry();
        new ShellTools(workspace).registerInto(registry);

        String result = registry.find("run_command").orElseThrow()
            .execute("{\"command\":\"exit 3\"}");

        assertTrue(result.contains("exit=3"), result);
    }

    @Test void secretsAreStrippedFromTheChildEnvironment() {
        var environment = new HashMap<String, String>(Map.of(
            "PATH", "/usr/bin",
            "DEEPSEEK_API_KEY", "sk-secret",
            "LIFETWIN_QQ_TOKEN", "token",
            "MY_PASSWORD", "hunter2",
            "AWS_CREDENTIALS", "x",
            "HOME", "/home/me"));

        ShellTools.stripSecrets(environment);

        assertEquals(Map.of("PATH", "/usr/bin", "HOME", "/home/me"), environment);
    }

    @Test void commandsRunInsideTheWorkspaceRoot() throws Exception {
        var workspace = new Workspace(root, trash);
        var registry = new ToolRegistry();
        new ShellTools(workspace).registerInto(registry);

        // Both cmd and POSIX shells can create and observe a file through the working directory.
        String create = registry.find("run_command").orElseThrow()
            .execute("{\"command\":\"echo marker > probe.txt\"}");
        assertTrue(create.contains("exit=0"), create);
        assertTrue(java.nio.file.Files.exists(root.resolve("probe.txt")), "命令必须在工作区根目录执行");
    }

    /**
     * 输出超过上限时必须**继续排空管道**，而不是停止读取。
     *
     * <p>这条用例盯的是 P-10：读取循环原来在上限处 {@code break}，于是管道写满、子进程阻塞，
     * 一直挂到 {@code timeout_seconds}（默认 180 s，上限 900 s）——用户看到的是「命令卡住了」。
     * 一个只写 160 KB 的子进程本该立刻结束，所以这里用 20 s 超时 + 10 s 上限来卡它：
     * 修好之后它在秒级返回，并且留下明确的截断标记。
     */
    @Test void aChattyChildIsDrainedToEofInsteadOfBlockingUntilTheTimeout() throws Exception {
        var workspace = new Workspace(root, trash);
        var registry = new ToolRegistry();
        new ShellTools(workspace).registerInto(registry);

        long started = System.nanoTime();
        String result = registry.find("run_command").orElseThrow()
            .execute("{\"command\":\"" + flood(ShellTools.defaultShell().name()) + "\",\"timeout_seconds\":20}");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertTrue(result.contains("exit=0"), result.substring(0, Math.min(200, result.length())));
        assertTrue(result.contains("输出已截断"), "超上限必须留下明确的截断标记");
        assertTrue(elapsedMs < 10_000, "排空管道后应当秒级返回，不能挂满超时：实耗 " + elapsedMs + "ms");
    }

    /** 一个「写很多、然后立刻退出」的命令；三种 shell 各有各的写法。 */
    private static String flood(String shellName) {
        return switch (shellName) {
            case "bash" -> "yes xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx | head -n 4000";
            case "cmd" -> "for /L %i in (1,1,4000) do @echo xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx";
            default -> "1..4000 | ForEach-Object { 'xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx' }";
        };
    }
}
