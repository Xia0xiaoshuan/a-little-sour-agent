package life.spf.plugins.qq;

import life.spf.ext.ExtensionContext;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Assembles the bounded context a model may use to draft a QQ reply. Isolation is the point: only
 * the current conversation's own recent turns are included (each QQ conversation has its own session
 * id), plus project tasks that actually corroborate the incoming message and the user's confirmed
 * preferences. Content from other private chats lives under other session ids and is never pulled
 * in, so a semantically similar message elsewhere cannot leak into this reply.
 *
 * <p>Deterministic and model-free; it only selects and formats existing memory.
 */
public final class ReplyContext {
    public record Assembled(String text, List<String> matchedTasks) {}

    private static final Pattern LATIN = Pattern.compile("[a-z0-9]{3,}");
    private static final Pattern CJK = Pattern.compile("[\\p{IsHan}]{2,}");
    private static final Set<String> SKIP = Set.of("task","short","long","future","open","active","done","com","org");

    private final ExtensionContext context;
    private final String scope;

    /**
     * @param context 内核上下文：人设措辞、本会话历史、项目事实都从这里取。
     *                插件读不到别人的会话，也不该自己拼一套记忆查询。
     */
    public ReplyContext(ExtensionContext context) {
        if (context == null) throw new IllegalArgumentException("起草上下文需要内核上下文");
        this.context = context;
        this.scope = context.scope();
    }

    /**
     * Build context for drafting a reply in {@code session} (this conversation only).
     * @param session this conversation's session id; @param inboundBody the message to answer.
     */
    public Assembled assemble(String session, String inboundBody) throws Exception {
        var sb = new StringBuilder(context.personaVoice());

        // (1) This conversation's own recent turns — scoped strictly by session id.
        var turns = context.transcript(session, 2000);
        if (!turns.isEmpty()) {
            sb.append("本会话近期对话:\n");
            for (var turn : turns) {
                sb.append(turn.role().equals("user") ? "对方" : "我").append(": ").append(turn.content()).append('\n');
            }
        }

        // (2) Project tasks / commitments that corroborate the incoming message.
        var terms = tokens(inboundBody);
        var matched = new ArrayList<String>();
        var tasksBlock = new StringBuilder();
        for (var fact : context.facts().recallEntries("")) {
            boolean taskLike = fact.kind().equals("task-checkpoint") || fact.kind().startsWith("commitment-");
            if (!taskLike) continue;
            if (!shares(fact.body(), terms)) continue;
            matched.add(fact.subject());
            String line = "- " + oneLine(fact.body()) + "\n";
            if (tasksBlock.length() + line.length() <= 1200) tasksBlock.append(line);
        }
        if (tasksBlock.length() > 0) sb.append("相关任务:\n").append(tasksBlock);

        // (3) Confirmed preferences / profile the user has explicitly approved.
        var prefs = new StringBuilder();
        for (var fact : context.facts().recallEntries("")) {
            if (!fact.kind().equals("user-confirmed")) continue;
            String line = "- " + oneLine(fact.body()) + "\n";
            if (prefs.length() + line.length() <= 800) prefs.append(line);
        }
        if (prefs.length() > 0) sb.append("已确认偏好:\n").append(prefs);

        return new Assembled(sb.toString(), List.copyOf(matched));
    }

    /** Latin words plus CJK character bigrams, so "方案进度" corroborates a task mentioning "方案". */
    private static Set<String> tokens(String body) {
        var set = new HashSet<String>();
        if (body == null) return set;
        String lower = body.toLowerCase(Locale.ROOT);
        var latin = LATIN.matcher(lower);
        while (latin.find()) { String t = latin.group(); if (!SKIP.contains(t)) set.add(t); }
        var cjk = CJK.matcher(body);
        while (cjk.find()) {
            String run = cjk.group();
            for (int i = 0; i + 2 <= run.length(); i++) set.add(run.substring(i, i + 2));
        }
        return set;
    }

    private static boolean shares(String body, Set<String> terms) {
        if (terms.isEmpty() || body == null) return false;
        String lower = body.toLowerCase(Locale.ROOT);
        for (String t : terms) if (lower.contains(t)) return true;
        return false;
    }

    private static String oneLine(String body) {
        String flat = body.replace("\r", " ").replace("\n", " ").strip();
        return flat.length() > 160 ? flat.substring(0, 160) + "…" : flat;
    }
}
