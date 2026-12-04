package life.spf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Append-only local record of autonomy decisions, written as Markdown and committed to a dedicated
 * git repository. The ledger lives in its own directory and owns its own repo, so commits never
 * touch the user's project working tree — the blast radius is exactly the ledger file. Each entry
 * records what happened (propose/confirm/reject/execute/promote), the scenario, risk tier, who
 * authorised it (human or mastery), and the outcome.
 */
public final class Ledger {
    private final Path directory;
    private final Path file;
    private final boolean git;

    public Ledger(Path directory) throws Exception {
        this(directory, true);
    }

    /** {@code commit=false} writes the Markdown but skips git (useful when git is unavailable). */
    public Ledger(Path directory, boolean commit) throws Exception {
        this.directory = Files.createDirectories(directory).toRealPath();
        this.file = this.directory.resolve("LEDGER.md");
        if (!Files.exists(file)) {
            Files.writeString(file, "# LifeTwin 自主台账\n\n记录每一次计划决策、确认与执行。由系统自动追加，提交到本目录独立的 git 仓库。\n\n", StandardCharsets.UTF_8);
        }
        boolean enabled = commit && hasGit();
        if (enabled && !Files.isDirectory(this.directory.resolve(".git"))) enabled = initRepo();
        this.git = enabled;
    }

    public record Entry(String event, String scenario, String risk, String decidedBy, String detail, String outcome) {}

    /** Append one entry and, if git is active, commit just the ledger file. Returns the commit hash or null. */
    public synchronized String record(Entry entry) throws Exception {
        String stamp = OffsetDateTime.now().toString();
        String row = "## " + stamp + " · " + safe(entry.event()) + "\n"
            + "- 场景: " + value(entry.scenario()) + "\n"
            + "- 风险档: " + value(entry.risk()) + "\n"
            + "- 决定方: " + value(entry.decidedBy()) + "\n"
            + "- 详情: " + value(entry.detail()) + "\n"
            + "- 结果: " + value(entry.outcome()) + "\n\n";
        Files.writeString(file, row, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        if (!git) return null;
        run("add", "--", "LEDGER.md");
        // Nothing to commit if the file content was identical; tolerate that.
        if (run("diff", "--cached", "--quiet") == 0) return null;
        run("commit", "-m", "ledger: " + safe(entry.event()) + (entry.scenario() == null ? "" : " [" + safe(entry.scenario()) + "]"));
        var head = capture("rev-parse", "HEAD");
        return head.isBlank() ? null : head.trim();
    }

    public Path file() { return file; }
    public boolean committing() { return git; }

    private boolean initRepo() throws Exception {
        if (run("init") != 0) return false;
        run("config", "user.name", "LifeTwin");
        run("config", "user.email", "lifetwin@localhost");
        run("config", "commit.gpgSign", "false");
        return true;
    }

    private static boolean hasGit() {
        try {
            var p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (IOException | InterruptedException unavailable) {
            return false;
        }
    }

    // All git runs are scoped to the ledger directory with hooks disabled.
    private int run(String... args) throws Exception {
        return process(args).waitFor();
    }

    private String capture(String... args) throws Exception {
        Process p = process(args);
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }

    private Process process(String... args) throws IOException {
        var command = new ArrayList<String>();
        command.add("git");
        command.add("-C"); command.add(directory.toString());
        command.add("-c"); command.add("core.hooksPath=");
        command.add("-c"); command.add("commit.gpgSign=false");
        command.addAll(Arrays.asList(args));
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    private static String value(String text) { return text == null || text.isBlank() ? "—" : safe(text); }
    private static String safe(String text) { return text == null ? "" : text.replace("\r", " ").replace("\n", " ").trim(); }
}
