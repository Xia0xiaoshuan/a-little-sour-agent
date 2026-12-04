package life.spf;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * 两个项目的证据对照。
 *
 * <p>它不再自己开数据库：原来每个调查线程都 {@code new Memory(url)}，一次对照就在同一个库上
 * 多开两条连接（P-02 的一个具体来源）。现在两个线程共用调用方那条记忆，
 * 而那条记忆的读写都在存储 owner 的监视器里，所以并发取证不会互相踩。
 */
final class ProjectReview {
    record Finding(Path root, String report) {}

    static Finding investigate(Memory db, Path project) throws Exception {
        Path root = project.toRealPath();
        String scope = db.projectScope(root.toString());
        var lines = new ArrayList<String>();
        lines.add("# " + root.getFileName());
        lines.add("Project: " + root);
        for (String name : List.of("pom.xml","package.json","pyproject.toml","README.md","index.html","src/main.ts")) {
            Path file = root.resolve(name);
            if (Files.isRegularFile(file) && file.toRealPath().startsWith(root))
                lines.add("- Observed file: " + name);
        }
        for (String subject : db.documentSubjects(scope))
            lines.add("- " + ProjectEvidence.verify(db, root, subject));
        lines.add("Runtime and gameplay tests: not executed by this review.");
        return new Finding(root, String.join("\n", lines));
    }

    static String compare(Memory db, Path left, Path right) throws Exception {
        Path first = left.toRealPath();
        Path second = right.toRealPath();
        if (first.equals(second)) throw new IllegalArgumentException("Choose two distinct projects");
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> investigate(db, first));
            var b = workers.submit(() -> investigate(db, second));
            return a.get().report() + "\n\n" + b.get().report() + "\n";
        }
    }

    static String coordinated(Memory db, Path left, Path right, LifeTwinRuntime.Model model) throws Exception {
        Path a = left.toRealPath();
        Path b = right.toRealPath();
        if (a.equals(b)) throw new IllegalArgumentException("Choose two distinct projects");
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> analyze(investigate(db,a),model));
            var second = workers.submit(() -> analyze(investigate(db,b),model));
            var evidence = first.get() + "\n\n" + second.get();
            String summary = model.answer(evidence,"分别汇总两个项目的入口、证据、冲突与待验证事项。只使用给定材料。");
            return "# Coordinator\n" + summary + "\n\n" + evidence;
        }
    }

    private static String analyze(Finding finding, LifeTwinRuntime.Model model) throws Exception {
        String source = finding.report().replace(finding.root().toString(),finding.root().getFileName().toString());
        if (source.length() > 12000) throw new IllegalArgumentException("Review exceeds branch evidence budget");
        Memory.checkText(source);
        String answer = model.answer(source,"作为项目调查员，区分文件观察、文档声明和运行验证，用中文简要报告并列出来源。");
        Memory.checkText(answer);
        return source + "\n\n## Investigator\n" + answer;
    }
}
