package life.spf;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;

/**
 * Builds the agent's self-portrait: a concise, structured summary of its own codebase so it can
 * reason accurately about what it is and how it works, instead of guessing. It reads the leading
 * class Javadoc of every {@code life.spf} source file (the one-sentence intent each class already
 * documents) plus the top headings of the Markdown docs, and renders a grouped Markdown digest.
 *
 * <p>Deterministic and model-free. The digest is stored in memory as a {@code self-knowledge} fact
 * and injected into chat context when the user asks the agent about itself or the project.
 */
public final class ProjectDigest {
    public record ClassNote(String name, String summary) {}

    private static final Pattern CLASS_DOC = Pattern.compile(
        "/\\*\\*(.*?)\\*/\\s*(?:@[\\w.]+(?:\\([^)]*\\))?\\s*)*(?:public\\s+|final\\s+|abstract\\s+)*(?:class|interface|enum|record)\\s+(\\w+)",
        Pattern.DOTALL);

    /** First sentence of a Javadoc block, with the leading {@code *} margins and tags stripped. */
    static String firstSentence(String javadoc) {
        String text = javadoc.replaceAll("(?m)^\\s*\\*\\s?", " ")
            .replaceAll("\\{@\\w+\\s+([^}]*)}", "$1").replaceAll("\\s+", " ").trim();
        int stop = -1;
        for (String end : new String[]{"。", ". ", "．"}) {
            int i = text.indexOf(end);
            if (i >= 0 && (stop < 0 || i < stop)) stop = i + (end.equals(". ") ? 1 : end.length());
        }
        String sentence = stop > 0 ? text.substring(0, stop) : text;
        return sentence.length() > 220 ? sentence.substring(0, 220) + "…" : sentence.trim();
    }

    /** Extract (class name, first-sentence summary) for every documented top-level type in a source file. */
    static List<ClassNote> notesIn(String source) {
        var out = new ArrayList<ClassNote>();
        var m = CLASS_DOC.matcher(source);
        while (m.find()) {
            String summary = firstSentence(m.group(1));
            if (!summary.isBlank()) out.add(new ClassNote(m.group(2), summary));
        }
        return out;
    }

    /** Scan {@code src/main/java/life/spf} and the Markdown docs, returning a grouped self-portrait. */
    public String build(Path projectRoot) throws IOException {
        Path javaRoot = projectRoot.resolve("src/main/java/life/spf");
        var notes = new TreeMap<String, String>();
        if (Files.isDirectory(javaRoot)) {
            try (Stream<Path> files = Files.walk(javaRoot)) {
                for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                    for (ClassNote n : notesIn(Files.readString(f))) notes.putIfAbsent(n.name(), n.summary());
                }
            }
        }
        var sb = new StringBuilder("# SPF LifeTwin 自我认识（自动生成）\n\n");
        sb.append("我是一个单用户本地智能体框架，运行在你的电脑上。核心机制：记忆、风险门(AUTO/CONFIRM/FORBIDDEN)、")
          .append("掌握度(重复场景先人工审核、学会后自主接管)、md 台账+git、确定性流程捕获与回放(少用模型)。\n\n");
        sb.append("## 我由这些模块组成（共 ").append(notes.size()).append(" 个类）\n\n");
        for (var e : notes.entrySet()) sb.append("- **").append(e.getKey()).append("** — ").append(e.getValue()).append("\n");

        Path docs = projectRoot.resolve("docs");
        if (Files.isDirectory(docs)) {
            sb.append("\n## 设计文档\n\n");
            try (Stream<Path> md = Files.list(docs)) {
                for (Path d : (Iterable<Path>) md.filter(p -> p.toString().endsWith(".md")).sorted()::iterator) {
                    String first = Files.readAllLines(d).stream().filter(l -> l.startsWith("#")).findFirst().orElse("");
                    sb.append("- `docs/").append(d.getFileName()).append("`")
                      .append(first.isBlank() ? "" : " — " + first.replaceAll("^#+\\s*", "")).append("\n");
                }
            }
        }
        return sb.toString();
    }
}
