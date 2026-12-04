package life.spf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * The coding hands for a user-chosen workspace folder: list and read files (AUTO), and — under the
 * risk gate — write files and run commands (CONFIRM). This is what lets the agent actually work and
 * develop inside a folder you point it at, not just the bundled project.
 *
 * <p>Every path is resolved inside the workspace root and rejected if it escapes (so the agent can
 * never read or overwrite files outside the folder you selected). Writes and runs are CONFIRM-tier:
 * they are proposed and wait for your approval until the scenario is mastered. Command output and
 * file reads are capped; runs have a hard timeout and process-tree kill.
 */
public final class WorkspaceTools {
    private final Path root;
    private final int runTimeoutSeconds;

    public WorkspaceTools(Path root) throws IOException { this(root, 120); }
    public WorkspaceTools(Path root, int runTimeoutSeconds) throws IOException {
        this.root = root.toRealPath();
        if (!Files.isDirectory(this.root)) throw new IllegalArgumentException("工作区不是文件夹: " + root);
        this.runTimeoutSeconds = runTimeoutSeconds;
    }

    public Path root() { return root; }

    /** Tool registry for an {@link ActionLoop} scoped to this workspace. */
    public Map<String,ActionLoop.Tool> registry() {
        var map = new LinkedHashMap<String,ActionLoop.Tool>();
        map.put("list", this::list);
        map.put("read-file", this::readFile);
        map.put("write-file", this::writeFile);
        map.put("run-command", this::runCommand);
        return map;
    }

    /** Risk tiers for workspace tools: reads AUTO, writes/runs CONFIRM, nothing here is auto-destructive. */
    public static final ActionLoop.RiskPolicy POLICY = tool -> switch (tool) {
        case "list", "read-file" -> ActionLoop.Risk.AUTO;
        case "write-file", "run-command" -> ActionLoop.Risk.CONFIRM;
        default -> ActionLoop.Risk.FORBIDDEN;
    };

    /** List entries under a workspace-relative dir (blank = root). Dirs end with '/'. */
    String list(String relative) throws Exception {
        Path dir = relative == null || relative.isBlank() ? root : resolve(relative, false);
        if (!Files.isDirectory(dir)) throw new IllegalArgumentException("不是文件夹: " + relative);
        try (Stream<Path> entries = Files.list(dir)) {
            var out = new ArrayList<String>();
            for (Path p : (Iterable<Path>) entries.sorted()::iterator)
                out.add(Files.isDirectory(p) ? p.getFileName() + "/" : p.getFileName().toString());
            return out.isEmpty() ? "(空文件夹)" : String.join("\n", out);
        }
    }

    /** Read a workspace file as numbered lines. Argument: a relative path, optionally "path:from-to". */
    String readFile(String argument) throws Exception {
        String rel = argument; int from = 1, to = Integer.MAX_VALUE;
        int colon = argument.lastIndexOf(':');
        if (colon > 0 && argument.indexOf('-', colon) > 0) {
            String[] span = argument.substring(colon + 1).split("-", 2);
            try { from = Integer.parseInt(span[0].trim()); to = Integer.parseInt(span[1].trim()); rel = argument.substring(0, colon); }
            catch (NumberFormatException keepWhole) { from = 1; to = Integer.MAX_VALUE; rel = argument; }
        }
        if (from < 1 || to < from) throw new IllegalArgumentException("行号区间无效");
        Path target = resolve(rel, false);
        if (!Files.isRegularFile(target)) throw new IllegalArgumentException("不是文件: " + rel);
        if (Files.size(target) > 2_000_000) throw new IllegalArgumentException("文件太大(>2MB)");
        var lines = Files.readAllLines(target, StandardCharsets.UTF_8);
        var out = new StringBuilder();
        for (int n = from; n <= Math.min(to, lines.size()); n++) {
            String line = n + "| " + lines.get(n - 1) + "\n";
            if (out.length() + line.length() > 14_000) { out.append("… (截断)\n"); break; }
            out.append(line);
        }
        return out.isEmpty() ? "(空或越界)" : out.toString();
    }

    /** Write a file. Argument: "relative/path|<full content>". Creates parent dirs. CONFIRM-tier. */
    String writeFile(String argument) throws Exception {
        int bar = argument.indexOf('|');
        if (bar < 0) throw new IllegalArgumentException("write-file 参数应为 路径|内容");
        String rel = argument.substring(0, bar).trim();
        String content = argument.substring(bar + 1);
        Path target = resolve(rel, true);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
        return "已写入 " + rel + "（" + content.length() + " 字符）";
    }

    /** Run a command in the workspace. The interpreter is probed, never assumed. CONFIRM-tier. */
    String runCommand(String command) throws Exception {
        if (command == null || command.isBlank()) throw new IllegalArgumentException("没有命令");
        var shell = life.spf.tools.ShellTools.defaultShell();
        ProcessBuilder pb = new ProcessBuilder(shell.command(command));
        pb.directory(root.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        var out = new StringBuilder();
        var reader = p.inputReader(StandardCharsets.UTF_8);
        var pump = new Thread(() -> { try { int c; while ((c = reader.read()) != -1 && out.length() < 20_000) out.append((char) c); } catch (IOException ignored) {} });
        pump.setDaemon(true); pump.start();
        if (!p.waitFor(runTimeoutSeconds, TimeUnit.SECONDS)) {
            p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); p.waitFor(5, TimeUnit.SECONDS);
            pump.join(1000);
            return "exit=-1 (超时 " + runTimeoutSeconds + "s)\n" + out;
        }
        pump.join(2000);
        return "exit=" + p.exitValue() + "\n" + (out.isEmpty() ? "(无输出)" : out.toString());
    }

    /** Resolve a workspace-relative path and reject anything escaping the root. */    private Path resolve(String relative, boolean forWrite) throws IOException {
        if (relative == null || relative.isBlank()) throw new IllegalArgumentException("需要工作区内的相对路径");
        Path target = root.resolve(relative).normalize();
        if (!target.startsWith(root)) throw new IllegalArgumentException("路径越出工作区: " + relative);
        if (!forWrite && Files.exists(target) && !target.toRealPath().startsWith(root))
            throw new IllegalArgumentException("路径越出工作区: " + relative);
        return target;
    }
}
