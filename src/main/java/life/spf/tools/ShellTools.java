package life.spf.tools;

import life.spf.agent.ToolRegistry;
import life.spf.agent.ToolResult;
import life.spf.agent.ToolSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * The shell hand. One command per call, always inside the workspace, always bounded in time and output.
 *
 * <p>The shell is <b>probed, not assumed</b>: constructing this class runs a trivial command through each
 * candidate interpreter and keeps the first that actually works. A machine can have git-bash installed
 * and still fail to start it (a locked executable, a confined process, a broken PATH), and a tool that
 * assumes otherwise turns every command into a confusing non-zero exit.
 *
 * <p>Secrets are stripped from the child environment, so a command cannot echo the user's keys.
 */
public final class ShellTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_OUTPUT = 20_000;
    private static final int MAX_TIMEOUT = 900;

    /** A shell that has been proven to start on this machine. */
    public record Shell(String name, List<String> prefix) {
        public List<String> command(String line) {
            var full = new ArrayList<>(prefix);
            full.add(line);
            return full;
        }
    }

    private static volatile Shell cached;

    /** The probed shell, detected once per process (probing spawns up to four processes). */
    public static Shell defaultShell() {
        Shell local = cached;
        if (local == null) {
            synchronized (ShellTools.class) {
                local = cached;
                if (local == null) {
                    local = detect();
                    cached = local;
                }
            }
        }
        return local;
    }

    /** For tests and callers that need a specific interpreter. */
    public static void overrideShell(Shell shell) { cached = shell; }

    private final Workspace workspace;
    private final Shell shell;

    public ShellTools(Workspace workspace) { this(workspace, defaultShell()); }

    public ShellTools(Workspace workspace, Shell shell) {
        this.workspace = workspace;
        this.shell = shell;
    }

    public Shell shell() { return shell; }

    public void registerInto(ToolRegistry registry) {
        registry.add(ToolSpec.of("run_command")
            .description("在工作区根目录执行一条命令，返回退出码和输出。输出超过上限会截断。"
                + "适合构建、测试、git 查询、安装依赖。不要用它做交互式操作。")
            .parameters(ToolSpec.objectSchema(List.of(
                ToolSpec.Param.required("command", "string", "要执行的命令行"),
                ToolSpec.Param.optional("timeout_seconds", "integer", "超时秒数，默认 180，最大 900"))))
            .risk(ToolSpec.Risk.CONFIRM)
            .maxResultChars(24_000)
            .imageHandler(this::runCommand)
            .build());
    }

    private ToolResult runCommand(String argumentsJson) throws Exception {
        var args = JSON.readTree(argumentsJson);
        String command = text(args, "command", "").strip();
        if (command.isEmpty()) throw new IllegalArgumentException("没有命令");
        int timeout = Math.max(1, Math.min(MAX_TIMEOUT, integer(args, "timeout_seconds", 180)));

        var builder = new ProcessBuilder(shell.command(command));
        builder.directory(workspace.root().toFile());
        builder.redirectErrorStream(true);
        stripSecrets(builder.environment());

        Process process = builder.start();
        // 上限之内留下，上限之外丢弃，但管道一直读到 EOF：停在半路会让子进程阻塞在写满的管道上，
        // 于是一条只输出很多的普通命令会挂满 timeout_seconds（P-10）。
        // stderr 已经被 redirectErrorStream 并进 stdout，所以这一条管道就是「两个流」，
        // 读到 EOF 即两个流都排空。
        var captured = new life.spf.CappedOutput(MAX_OUTPUT);
        var reader = process.inputReader(StandardCharsets.UTF_8);
        var pump = new Thread(() -> life.spf.CappedOutput.drain(reader, captured));
        pump.setDaemon(true);
        pump.start();

        if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            pump.join(1000);
            return ToolResult.failed(header("超时(" + timeout + "s)") + cap(captured));
        }
        pump.join(2000);
        int exit = process.exitValue();
        String result = header("exit=" + exit) + cap(captured);
        return exit == 0 ? ToolResult.of(result) : ToolResult.failed(result);
    }

    private String header(String status) {
        return status + "  shell=" + shell.name() + "\n";
    }

    /** 取已经收集到的输出；截断标记由 {@link life.spf.CappedOutput#text()} 负责加。 */
    private static String cap(life.spf.CappedOutput captured) {
        String output = captured.text();
        return output.isBlank() ? "(无输出)" : output;
    }

    /** Removes anything that looks like a credential before the child can read it. */
    static void stripSecrets(Map<String, String> environment) {
        environment.keySet().removeIf(key -> {
            String upper = key.toUpperCase(Locale.ROOT);
            return upper.contains("KEY") || upper.contains("TOKEN") || upper.contains("SECRET")
                || upper.contains("PASSWORD") || upper.contains("CREDENTIAL");
        });
    }

    /** First shell that actually starts wins; an interpreter that fails to launch is skipped. */
    public static Shell detect() {
        var candidates = new ArrayList<Shell>();
        for (String bash : new String[]{
            "C:/Program Files/Git/bin/bash.exe", "C:/Program Files/Git/usr/bin/bash.exe",
            "/usr/bin/bash", "/bin/bash"}) {
            if (Files.isRegularFile(Path.of(bash))) candidates.add(new Shell("bash", List.of(bash, "-lc")));
        }
        candidates.add(new Shell("pwsh", List.of("pwsh.exe", "-NoProfile", "-NonInteractive", "-Command")));
        candidates.add(new Shell("powershell",
            List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-Command")));
        candidates.add(new Shell("cmd", List.of("cmd.exe", "/c")));
        for (var candidate : candidates) if (starts(candidate)) return candidate;
        return new Shell("cmd", List.of("cmd.exe", "/c"));
    }

    private static boolean starts(Shell shell) {
        try {
            var builder = new ProcessBuilder(shell.command("echo lifetwin-shell-probe"));
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output;
            try (var stream = process.getInputStream()) {
                output = new String(stream.readNBytes(4096), StandardCharsets.UTF_8);
            }
            boolean exited = process.waitFor(8, TimeUnit.SECONDS);
            if (!exited) process.destroyForcibly();
            return exited && process.exitValue() == 0 && output.contains("lifetwin-shell-probe");
        } catch (Exception unavailable) {
            return false;
        }
    }

    private static String text(JsonNode args, String name, String fallback) {
        var node = args == null ? null : args.get(name);
        return node == null || node.isNull() ? fallback : node.asText(fallback);
    }

    private static int integer(JsonNode args, String name, int fallback) {
        var node = args == null ? null : args.get(name);
        if (node == null || node.isNull()) return fallback;
        return node.isNumber() ? node.asInt() : fallback;
    }
}
