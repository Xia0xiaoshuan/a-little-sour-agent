package life.spf;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.*;
import tools.jackson.databind.*;

/**
 * The learning flywheel that makes the twin better the more it is used. Every interaction is observed
 * for a durable signal about how the user wants things done — an explicit "记住…", a stated habit or
 * preference, or a correction — and that signal is distilled into a long-lived SEMANTIC memory fact.
 * Repeating the same preference reinforces it (a count goes up), so the strongest signals rise to the
 * top. {@link #recall} feeds the top preferences back into every prompt, closing the loop: use →
 * capture → store → feedback → better answers → more use.
 *
 * <p>Deterministic and model-free: extraction is pattern-based and storage is the existing versioned
 * memory. Learning lives in symbolic memory, not model weights — consistent with the rest of the system.
 */
public final class LearningLoop {
    static final String KIND = "learned-preference";
    private static final int MAX_LEN = 240;
    // Signals that a turn states a durable preference/instruction/correction worth keeping.
    private static final List<Pattern> TRIGGERS = List.of(
        Pattern.compile("^(?:请)?记住[:：, ]*(.+)$"),
        Pattern.compile("^(?:我)?(?:喜欢|习惯|倾向于?|偏好|希望你?|想要你?)[:：, ]*(.+)$"),
        Pattern.compile("^(?:以后|下次|今后|默认|一律|一般)[:：, ]*(.+)$"),
        Pattern.compile("^(?:不要|别|不准|不许|千万别)[:：, ]*(.+)$"),
        Pattern.compile("^(?:记一下|备注|约定|规则)[:：, ]*(.+)$"));

    private final Memory memory;
    private final ObjectMapper json = new ObjectMapper();

    public LearningLoop(Memory memory) { this.memory = memory; }

    public record Preference(String subject, String text, int count) {}

    /** Pull a durable preference out of one user turn, if present, and reinforce it. Returns it or null. */
    public Preference observe(String scope, String userText, String origin) throws Exception {
        if (scope == null || userText == null) return null;
        String signal = extract(userText);
        if (signal == null) return null;
        String polarity = userText.strip().matches("^(?:不要|别|不准|不许|千万别).*") ? "不要：" : "";
        return reinforce(scope, polarity + signal, origin == null || origin.isBlank() ? "local user" : origin);
    }

    /** The user's stated preference portion of a trigger phrase, trimmed and bounded; null if none. */
    static String extract(String userText) {
        String line = userText.strip().split("\\R", 2)[0].strip();
        if (line.length() < 2 || line.length() > 400) return null;
        for (Pattern p : TRIGGERS) {
            Matcher m = p.matcher(line);
            if (m.matches()) {
                String body = m.group(1).strip().replaceAll("[。.!！]+$", "");
                if (body.length() >= 2 && body.length() <= MAX_LEN) return body;
            }
        }
        return null;
    }

    /** Upsert a preference keyed by its normalized text; increment the count if it recurs. */
    private Preference reinforce(String scope, String text, String origin) throws Exception {
        String subject = "@learned/" + hash(normalize(text));
        var prior = memory.latest(scope, subject);
        int count = 1;
        if (prior.isPresent()) {
            try { count = json.readTree(prior.get().body()).path("count").asInt(1) + 1; }
            catch (Exception malformed) { count = 2; }
        }
        String body = json.writeValueAsString(Map.of("text", text, "count", count));
        int version = prior.map(Memory.Fact::version).orElse(0);
        memory.append(scope, subject, version, body, origin, KIND);
        return new Preference(subject, text, count);
    }

    /** Top learned preferences, strongest first, formatted for a prompt. Empty string if none. */
    public String recall(String scope, int max) throws Exception {
        var prefs = all(scope);
        if (prefs.isEmpty()) return "";
        var out = new StringBuilder("已学到的你的偏好（越靠前越常被你强调）：\n");
        int n = 0;
        for (Preference p : prefs) {
            if (n++ >= max) break;
            out.append("- ").append(p.text()).append(p.count() > 1 ? "（×" + p.count() + "）" : "").append("\n");
        }
        return out.toString();
    }

    /** All learned preferences for a scope, ordered by reinforcement count desc. */
    public List<Preference> all(String scope) throws Exception {
        var prefs = new ArrayList<Preference>();
        for (var fact : memory.current(scope)) {
            if (!KIND.equals(fact.kind())) continue;
            try {
                var node = json.readTree(fact.body());
                prefs.add(new Preference(fact.subject(), node.path("text").asText(""), node.path("count").asInt(1)));
            } catch (Exception skip) { /* ignore malformed */ }
        }
        prefs.sort((a, b) -> Integer.compare(b.count(), a.count()));
        return prefs;
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}，。、！？：；“”‘’（）]", "");
    }
    private static String hash(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(d).substring(0, 16);
    }
}
