package life.spf.model;

/**
 * Token accounting reported by the provider for one request. Real numbers beat character estimates:
 * the context engine triggers compaction on {@code promptTokens}, not on a guess.
 */
public record Usage(int promptTokens, int completionTokens) {
    public static final Usage NONE = new Usage(0, 0);

    public int total() { return promptTokens + completionTokens; }

    public boolean known() { return promptTokens > 0 || completionTokens > 0; }
}
