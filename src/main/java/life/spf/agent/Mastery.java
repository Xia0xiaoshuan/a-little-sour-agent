package life.spf.agent;

/**
 * 某个「工具 + 参数」组合被人工批准过多少次。
 *
 * <p>掌握度的唯一作用是：同一个调用被人工连续批准到阈值之后，下一次不再问，直接放行。
 * 它<b>永远不能让硬红线放行</b>——{@link Gate#decide} 先跑硬红线，再跑风险等级，最后才轮到掌握度。
 * 它也不能把一个从未被批准过的新调用放行，因为场景是按参数精确匹配的（见 {@link Gate#scenario}）。
 *
 * <p>拒绝即清零：人工否掉一次，这个场景的累计批准数归零。宁可重新问，也不要拿旧信任去赌。
 */
public interface Mastery {

    /** 这个场景是否已经攒够批准次数。 */
    boolean mastered(String scenario);

    /** 这个场景目前累计被批准过几次。 */
    int approvals(String scenario);

    /** 人工批准了一次。 */
    void recordApproval(String scenario);

    /** 人工拒绝了一次：累计批准清零。 */
    void recordRefusal(String scenario);

    /** 不启用掌握度。无人值守、委派子智能体、以及任何不想扩大自主范围的场合都用它。 */
    Mastery NONE = new Mastery() {
        @Override public boolean mastered(String scenario) { return false; }
        @Override public int approvals(String scenario) { return 0; }
        @Override public void recordApproval(String scenario) { }
        @Override public void recordRefusal(String scenario) { }
    };
}
