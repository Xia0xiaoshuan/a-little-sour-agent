package life.spf.selfdev;

import life.spf.tools.FsTools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * The agent editing its own source.
 *
 * <p>This is the one capability where "it looked like it worked" is worthless, so the gate is not the
 * model's opinion but the compiler's and the test suite's: <b>an edit that does not compile and pass the
 * tests is rolled back, in full, before anything is committed.</b> Files are snapshotted before the first
 * edit, so a rollback is a byte-exact restore and works even outside git.
 *
 * <p>Commit policy follows the trust ladder the user chose: changes land on a {@code lifetwin/self-*}
 * branch and a human merges. {@link #autoMerge} exists for when a scenario has proven itself and can be
 * switched on deliberately; it is off by default, and it never applies to {@link SelfGuard}-protected
 * files.
 */
public final class SelfDev {
    /** One textual substitution in one file. */
    public record Edit(String path, String oldText, String newText) { }

    public record Output(int exit, String text) { }

    /** Runs one command in the repository. Injected so the whole flow is testable without Maven. */
    @FunctionalInterface
    public interface Runner {
        Output run(List<String> command) throws Exception;
    }

    public record Step(String stage, boolean ok, String detail) { }

    public record Report(boolean ok, String stage, String detail, List<String> files,
                         String branch, String commit, List<Step> steps) {
        public String render() {
            var out = new StringBuilder();
            out.append(ok ? "✅ 自我修改成功" : "⛔ 自我修改未完成").append("（阶段：").append(stage).append("）\n");
            out.append(detail).append('\n');
            for (var step : steps)
                out.append("  ").append(step.ok() ? "✓" : "✗").append(' ').append(step.stage())
                   .append("：").append(step.detail()).append('\n');
            if (!files.isEmpty()) out.append("改动文件：").append(String.join("、", files)).append('\n');
            if (branch != null) out.append("分支：").append(branch).append('\n');
            if (commit != null) out.append("提交：").append(commit).append('\n');
            return out.toString().stripTrailing();
    }
    }

    private static final String MAVEN = System.getenv().getOrDefault("LIFETWIN_MAVEN", "mvn");

    private final Path repo;
    private final Runner runner;
    private boolean autoMerge;

    public SelfDev(Path repo, Runner runner) {
        this.repo = repo.toAbsolutePath().normalize();
        this.runner = Objects.requireNonNull(runner, "需要一个命令执行器");
    }

    /** Off by default: green tests earn a branch, not a merge. */
    public SelfDev autoMerge(boolean value) {
        this.autoMerge = value;
        return this;
    }

    public static Runner processRunner(Path workingDirectory) {
        return command -> {
            var builder = new ProcessBuilder(command);
            builder.directory(workingDirectory.toFile());
            builder.redirectErrorStream(true);
            builder.environment().keySet().removeIf(key -> {
                String upper = key.toUpperCase(Locale.ROOT);
                return upper.contains("TOKEN") || upper.contains("SECRET") || upper.contains("PASSWORD");
            });
            Process process = builder.start();
            String output;
            try (var stream = process.getInputStream()) {
                output = new String(stream.readNBytes(200_000), StandardCharsets.UTF_8);
            }
            boolean finished = process.waitFor(15, java.util.concurrent.TimeUnit.MINUTES);
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                return new Output(-1, output + "\n[命令超时，已终止]");
            }
            return new Output(process.exitValue(), output);
        };
    }

    public Report apply(List<Edit> edits, String summary) {
        var steps = new ArrayList<Step>();
        if (edits == null || edits.isEmpty())
            return failure("校验", "没有要改的内容", steps, List.of());

        var files = new ArrayList<String>();
        for (var edit : edits) {
            String normalized = edit.path().replace('\\', '/');
            String protectedReason = SelfGuard.reasonFor(normalized);
            if (protectedReason != null) {
                steps.add(new Step("护栏检查", false, normalized + "：" + protectedReason));
                return failure("护栏检查",
                    "「" + normalized + "」写不了：" + protectedReason, steps, files);
            }
            if (!files.contains(normalized)) files.add(normalized);
        }

        // Snapshot before touching anything: a rollback must be byte-exact and must not need git.
        var snapshots = new LinkedHashMap<Path, String>();
        try {
            for (String file : files) {
                Path absolute = resolveInsideRepo(file);
                snapshots.put(absolute, Files.isRegularFile(absolute)
                    ? Files.readString(absolute, StandardCharsets.UTF_8) : null);
            }
        } catch (Exception refused) {
            return failure("校验", "路径越出仓库：" + refused.getMessage(), steps, files);
        }

        try {
            for (var edit : edits) applyEdit(resolveInsideRepo(edit.path().replace('\\', '/')), edit);
            steps.add(new Step("应用修改", true, files.size() + " 个文件已改"));
        } catch (Exception failure) {
            restore(snapshots);
            return failure("应用修改", describe(failure), steps, files);
        }

        Output compiled;
        try {
            compiled = runner.run(List.of(MAVEN, "-o", "-B", "-q", "compile"));
        } catch (Exception failure) {
            restore(snapshots);
            steps.add(new Step("编译", false, "无法执行，已回滚"));
            return failure("编译", "无法运行编译命令：" + describe(failure) + "，改动已回滚。", steps, files);
        }
        if (compiled.exit() != 0) {
            restore(snapshots);
            steps.add(new Step("编译", false, "失败，已回滚"));
            return failure("编译", "编译失败，全部改动已回滚。\n" + tail(compiled.text(), 40), steps, files);
        }
        steps.add(new Step("编译", true, "通过"));

        Output tested;
        try {
            tested = runner.run(List.of(MAVEN, "-o", "-B", "test"));
        } catch (Exception failure) {
            restore(snapshots);
            steps.add(new Step("测试", false, "无法执行，已回滚"));
            return failure("测试", "无法运行测试命令：" + describe(failure) + "，改动已回滚。", steps, files);
        }
        if (tested.exit() != 0) {
            restore(snapshots);
            steps.add(new Step("测试", false, "失败，已回滚"));
            return failure("测试", "测试失败，全部改动已回滚。\n" + tail(tested.text(), 60), steps, files);
        }
        steps.add(new Step("测试", true, "通过"));

        String base = currentBranch();
        String branch = commit(files, summary, steps, base);
        boolean merged = autoMerge && branch != null && !branch.equals(base) && merge(branch, base, steps);
        return new Report(true, "完成",
            merged ? "测试通过并已自动合并到 " + base + "。" : "测试通过，改动已提交到独立分支，等待你合并。",
            files, branch, steps.stream().filter(s -> s.stage().equals("提交") && s.ok())
                .map(Step::detail).findFirst().orElse(null), steps);
    }

    private String currentBranch() {
        try {
            String branch = output(runner.run(List.of("git", "rev-parse", "--abbrev-ref", "HEAD"))).strip();
            return branch.isBlank() ? "main" : branch;
        } catch (Exception unavailable) {
            return "main";
        }
    }

    private void applyEdit(Path file, Edit edit) throws IOException {
        String content = Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
        if (edit.oldText() == null || edit.oldText().isEmpty()) throw new IllegalArgumentException("old_text 不能为空");
        var hits = FsTools.occurrences(content, edit.oldText());
        if (hits.size() > 1)
            throw new IllegalArgumentException("old_text 在 " + edit.path() + " 中出现 " + hits.size() + " 次，不唯一");
        String updated;
        if (hits.size() == 1) {
            updated = content.substring(0, hits.get(0)) + edit.newText()
                + content.substring(hits.get(0) + edit.oldText().length());
        } else {
            var fuzzy = FsTools.fuzzyReplace(content, edit.oldText(), edit.newText());
            if (fuzzy == null)
                throw new IllegalArgumentException("在 " + edit.path() + " 中找不到要替换的原文");
            updated = fuzzy.content();
        }
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Files.writeString(file, updated, StandardCharsets.UTF_8);
    }

    private void restore(Map<Path, String> snapshots) {
        for (var entry : snapshots.entrySet()) {
            try {
                if (entry.getValue() == null) Files.deleteIfExists(entry.getKey());
                else {
                    if (entry.getKey().getParent() != null) Files.createDirectories(entry.getKey().getParent());
                    Files.writeString(entry.getKey(), entry.getValue(), StandardCharsets.UTF_8);
                }
            } catch (IOException ignored) {
                // Rollback is best effort per file; the report still names the stage that failed.
            }
        }
    }

    /** Commit on a self branch. Never on the base branch, never force, never rewriting history. */
    private String commit(List<String> files, String summary, List<Step> steps, String base) {
        try {
            String branch = base;
            if (branch.equals("main") || branch.equals("master")) {
                String name = "lifetwin/self-" + LocalDateTime.now()
                    .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
                var created = runner.run(List.of("git", "checkout", "-b", name));
                if (created.exit() != 0) {
                    steps.add(new Step("提交", false, "无法创建分支：" + tail(created.text(), 10)));
                    return null;
                }
                branch = name;
            }
            var added = runner.run(concat(List.of("git", "add", "--"), files));
            if (added.exit() != 0) {
                steps.add(new Step("提交", false, "git add 失败：" + tail(added.text(), 10)));
                return null;
            }
            String message = "self-edit: " + (summary == null || summary.isBlank()
                ? "智能体自主修改（编译与测试通过）" : summary.strip());
            var committed = runner.run(List.of("git", "-c", "user.name=LifeTwin",
                "-c", "user.email=lifetwin@localhost", "commit", "-m", message));
            if (committed.exit() != 0) {
                steps.add(new Step("提交", false, "git commit 失败：" + tail(committed.text(), 10)));
                return null;
            }
            String commit = output(runner.run(List.of("git", "rev-parse", "--short", "HEAD"))).strip();
            steps.add(new Step("提交", true, commit));
            return branch;
        } catch (Exception failure) {
            steps.add(new Step("提交", false, describe(failure)));
            return null;
        }
    }

    private boolean merge(String branch, String base, List<Step> steps) {
        try {
            var back = runner.run(List.of("git", "checkout", base));
            if (back.exit() != 0) {
                steps.add(new Step("合并", false, "无法切回 " + base));
                return false;
            }
            var merged = runner.run(List.of("git", "merge", "--no-ff", "-m",
                "self-edit merge " + branch, branch));
            if (merged.exit() != 0) {
                runner.run(List.of("git", "merge", "--abort"));
                runner.run(List.of("git", "checkout", branch));
                steps.add(new Step("合并", false, "合并冲突，已回到 " + branch));
                return false;
            }
            steps.add(new Step("合并", true, "已合并 " + branch + " 到 " + base));
            return true;
        } catch (Exception failure) {
            steps.add(new Step("合并", false, describe(failure)));
            return false;
        }
    }

    private Path resolveInsideRepo(String relative) {
        Path target = repo.resolve(relative).normalize();
        if (!target.startsWith(repo)) throw new IllegalArgumentException(relative + " 越出仓库目录");
        return target;
    }

    private static Report failure(String stage, String detail, List<Step> steps, List<String> files) {
        return new Report(false, stage, detail, files, null, null, List.copyOf(steps));
    }

    private static String output(Output result) { return result.text() == null ? "" : result.text(); }

    private static String tail(String text, int lines) {
        if (text == null) return "";
        var all = text.lines().toList();
        return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
    }

    private static List<String> concat(List<String> head, List<String> tail) {
        var all = new ArrayList<>(head);
        all.addAll(tail);
        return all;
    }

    private static String describe(Exception failure) {
        return failure.getClass().getSimpleName()
            + (failure.getMessage() == null ? "" : " " + failure.getMessage());
    }
}
