package life.spf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Runs short code snippets in a throwaway working directory with a hard timeout, so the agent can
 * actually try things — compute, parse, prototype — and improve itself, without the run touching the
 * project or hanging forever. Secrets in the environment (API keys, QQ token) are stripped from the
 * child, output is capped, and the whole process tree is force-killed on timeout.
 *
 * <p>Honest scope: this is a subprocess sandbox — it limits blast radius (fresh temp dir, no secrets,
 * bounded time/output), not a security boundary. When the Docker daemon is available, prefer true
 * isolation via {@code LIFETWIN_SANDBOX=docker} (network-off container). Running code is a CONFIRM-tier
 * action: the user approves until the scenario is mastered; it is never auto-run unreviewed.
 */
public final class Sandbox {
    public record Result(int exitCode, String output, boolean timedOut) {}

    private final Path scratchRoot;
    private final int timeoutSeconds;
    private final int maxOutputChars;

    public Sandbox(Path scratchRoot) { this(scratchRoot, 20, 20_000); }
    public Sandbox(Path scratchRoot, int timeoutSeconds, int maxOutputChars) {
        this.scratchRoot = scratchRoot;
        this.timeoutSeconds = timeoutSeconds;
        this.maxOutputChars = maxOutputChars;
    }

    /** Python interpreter for sandbox runs; the coursework python (has deps) or env override. */
    static String python() {
        String env = System.getenv("LIFETWIN_SANDBOX_PYTHON");
        if (env != null && !env.isBlank()) return env;
        for (String c : new String[]{"C:/Python314/python.exe", "C:/Python314/python"})
            if (Files.isRegularFile(Path.of(c))) return c;
        return "python";
    }

    /** Run a Python snippet. Returns exit code + captured stdout/stderr, or a timeout result. */
    public Result runPython(String code) throws IOException, InterruptedException {
        if (code == null || code.isBlank()) throw new IllegalArgumentException("No code to run");
        Files.createDirectories(scratchRoot);
        Path work = Files.createTempDirectory(scratchRoot, "sbx-");
        Path file = work.resolve("snippet.py");
        Files.writeString(file, code, StandardCharsets.UTF_8);
        try {
            var pb = new ProcessBuilder(python(), "-I", "-X", "utf8", file.toString());
            pb.directory(work.toFile());
            pb.redirectErrorStream(true);
            // Strip secrets so sandboxed code can never read the user's keys/tokens.
            var env = pb.environment();
            env.keySet().removeIf(k -> {
                String u = k.toUpperCase(Locale.ROOT);
                return u.contains("KEY") || u.contains("TOKEN") || u.contains("SECRET") || u.contains("PASSWORD");
            });
            Process p = pb.start();
            // 上限之内留下、其余丢弃，但管道一直读到 EOF——停在半路会让子进程阻塞在写满的管道上，
            // 于是一段「输出很多但立刻结束」的代码会挂满 timeoutSeconds（P-10）。
            // 收集器自己有锁，所以超时那条路可以在 pump 还没结束时取走已经读到的部分。
            var out = new CappedOutput(maxOutputChars);
            var reader = p.inputReader(StandardCharsets.UTF_8);
            // Drain on a daemon thread so a flood of output can't block the timeout.
            var pump = new Thread(() -> CappedOutput.drain(reader, out));
            pump.setDaemon(true);
            pump.start();
            boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                p.waitFor(5, TimeUnit.SECONDS);
                pump.join(1000);
                return new Result(-1, out.text() + "\n[超时 " + timeoutSeconds + "s，已终止]", true);
            }
            pump.join(2000);
            return new Result(p.exitValue(), out.text(), false);
        } finally {
            deleteTree(work);
        }
    }

    /** ActionLoop tool adapter: argument is the Python source; returns a readable run report. */
    String tool(String code) throws Exception {
        Result r = runPython(code);
        return "exit=" + r.exitCode() + (r.timedOut() ? " (超时)" : "") + "\n--- 输出 ---\n"
            + (r.output().isBlank() ? "(无输出)" : r.output());
    }

    private static void deleteTree(Path root) {
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }
}
