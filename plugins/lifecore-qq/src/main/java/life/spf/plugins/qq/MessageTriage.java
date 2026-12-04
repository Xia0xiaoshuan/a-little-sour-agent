package life.spf.plugins.qq;

import life.spf.ext.Facts;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Decides how much a message matters to the user, so a muted group's chatter does not drown the
 * one line that concerns them. The verdict combines message signals (private vs group, do-not-disturb,
 * @mention type) with corroboration from the user's own memory: if a message echoes an open task, a
 * commitment, or something they recently did, that raises its relevance even in a quiet group.
 *
 * <p>Deterministic and model-free. A connector supplies message metadata; the memory cross-reference
 * closes the loop ("what did I do / what do I owe") the user asked for.
 */
public final class MessageTriage {
    public enum Relevance { RELEVANT, MAYBE, NOISE }
    public record Verdict(Relevance relevance, String reason, List<String> matchedMemory) {}

    // 值得拿来印证的记忆种类：任务、承诺、记下的经历、复核结论。
    private static final Set<String> CORROBORATING = Set.of(
        "task-checkpoint", "commitment-open", "commitment-active", "commitment-done",
        "reported-experience", "verified-review", "executed-action");
    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{Nd}]{2,}");
    private static final int MIN_TERM = 2;

    private final Facts facts;
    private final String scope;

    /**
     * @param facts 内核给的记忆端口：读得到用户自己的任务与承诺，才谈得上「这条消息是否与你有关」
     * @param scope 项目作用域，由本体给出
     */
    public MessageTriage(Facts facts, String scope) {
        if (facts == null || scope == null || scope.isBlank())
            throw new IllegalArgumentException("判定来意需要记忆端口与项目作用域");
        this.facts = facts;
        this.scope = scope;
    }

    /** Classify one message against the project's current memory. */
    public Verdict assess(MessageInbox.Stored message) throws Exception {
        var terms = memoryTerms();
        var matched = corroborate(message.body(), terms);

        // Direct address always matters, group or not, muted or not.
        if (message.mention() == MessageInbox.Mention.DIRECT || message.kind() == MessageInbox.Kind.PRIVATE)
            return new Verdict(Relevance.RELEVANT,
                message.kind() == MessageInbox.Kind.PRIVATE ? "私聊消息" : "群内直接 @ 你", matched);

        // Group message with no direct mention: lean on memory corroboration.
        if (!matched.isEmpty()) {
            // Even a muted group surfaces if it echoes your own tasks/commitments.
            return new Verdict(Relevance.RELEVANT,
                (message.dnd() ? "免打扰群，但" : "群消息") + "与你的记忆相印证: " + String.join("、", matched), matched);
        }

        // @everyone with no personal corroboration: usually noise, more so when muted.
        if (message.mention() == MessageInbox.Mention.ALL)
            return message.dnd()
                ? new Verdict(Relevance.NOISE, "免打扰群的 @全体成员，且与你无印证", matched)
                : new Verdict(Relevance.MAYBE, "@全体成员但与你的记忆无印证，建议快速扫一眼", matched);

        // Plain group chatter.
        return message.dnd()
            ? new Verdict(Relevance.NOISE, "免打扰群的普通消息", matched)
            : new Verdict(Relevance.MAYBE, "群内普通消息，与你无直接印证", matched);
    }

    /** 收集可用于「相互印证」的记忆词条。 */
    private Set<String> memoryTerms() throws Exception {
        var terms = new HashSet<String>();
        for (var fact : facts.recallEntries("")) {
            if (!CORROBORATING.contains(fact.kind())) continue;
            // 从消息自己长出来的任务不参与印证。
            //
            // 这是一个正反馈：第一条「12516齐了」被记成任务后，它的正文会变成「记忆词条」，
            // 于是后面每一条同类群消息都能被自己「印证」成与你有关，再生成新任务、再扩大词表——
            // 用户看到的就是任务池里堆满「回应 12-516肖玲…：12516齐了」。
            // 自我指涉的词条不能当证据。
            if (fact.origin() != null && fact.origin().startsWith("message:")) continue;
            var matcher = TOKEN.matcher(fact.body());
            while (matcher.find()) {
                String term = matcher.group().toLowerCase(Locale.ROOT);
                if (term.length() >= MIN_TERM && !STOPWORDS.contains(term)) terms.add(term);
            }
        }
        return terms;
    }

    private static List<String> corroborate(String body, Set<String> terms) {
        if (terms.isEmpty() || body == null) return List.of();
        String lower = body.toLowerCase(Locale.ROOT);
        var hits = new ArrayList<String>();
        for (String term : terms) {
            if (lower.contains(term) && !hits.contains(term)) hits.add(term);
            if (hits.size() == 8) break;
        }
        Collections.sort(hits);
        return hits;
    }

    // Common low-signal tokens that would otherwise cause spurious corroboration.
    private static final Set<String> STOPWORDS = Set.of(
        "the","and","for","you","your","this","that","with","open","done","active","task",
        "local","user","的","了","和","在","是","我","你","他","它","这","那","com","org");
}
