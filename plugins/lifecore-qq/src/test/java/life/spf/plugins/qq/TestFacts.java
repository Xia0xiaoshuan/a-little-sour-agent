package life.spf.plugins.qq;

import life.spf.ext.Facts;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 测试用的记忆端口：进程内一张表，但版本、来源、当前值都按真端口的行为记账。
 *
 * <p>为什么不用真的 H2 + 内核记忆：插件测试拿不到内核的 {@code Memory}（包内可见），
 * 也不该为了跑一个判定用例把整个本体拖起来。这里只实现端口语义，
 * 「写入-读回」的行为和真实现一致，所以判定逻辑该测的还测得到。
 */
final class TestFacts implements Facts {

    private final Map<String, List<Entry>> versions = new LinkedHashMap<>();

    @Override public synchronized int remember(String subject, String body, String kind, String origin) {
        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("需要 subject");
        var history = versions.computeIfAbsent(subject, key -> new ArrayList<>());
        int version = history.size();
        history.add(new Entry(subject, body, kind, origin == null || origin.isBlank() ? "ext:qq" : origin));
        return version + 1;
    }

    /** 直接种一条事实，等价于「它在库里已经存在」。 */
    synchronized void seed(String subject, String body, String kind, String origin) {
        remember(subject, body, kind, origin);
    }

    @Override public synchronized List<String> recall(String prefix) {
        var out = new ArrayList<String>();
        for (var entry : current()) {
            if (prefix != null && !prefix.isBlank() && !entry.subject().startsWith(prefix)) continue;
            out.add(entry.subject() + ": " + entry.body());
        }
        return out;
    }

    @Override public synchronized List<Entry> recallEntries(String prefix) {
        var out = new ArrayList<Entry>();
        for (var entry : current()) {
            if (prefix != null && !prefix.isBlank() && !entry.subject().startsWith(prefix)) continue;
            out.add(entry);
        }
        return out;
    }

    @Override public synchronized Optional<String> latest(String subject) {
        var history = versions.get(subject);
        if (history == null || history.isEmpty()) return Optional.empty();
        return Optional.of(history.get(history.size() - 1).body());
    }

    /** 每个 subject 的当前版本（最后一条）。 */
    synchronized List<Entry> current() {
        var out = new ArrayList<Entry>();
        for (var history : versions.values()) {
            if (!history.isEmpty()) out.add(history.get(history.size() - 1));
        }
        return out;
    }
}
