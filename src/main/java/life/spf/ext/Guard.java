package life.spf.ext;

/**
 * 内核风险门的窄端口：只回答一件事——「这一步内核否决吗」。
 *
 * <p>为什么交给插件的是这个，而不是 {@code life.spf.agent.Gate}：插件能碰到的每个判断都必须单向。
 * 这个接口没有判定结论（只有否决原因）、没有掌握度、没有「批准一次」的入口，所以插件拿到它也不能
 * 给自己放行——它只能被内核否决。真正做判定的仍然是内核的 {@code Gate}，判定出口仍然只有一个。
 *
 * <p>为什么需要它：{@code ActionLoop} 是插件唯一能用的执行载体，而它原来从头到尾不引用 {@code Gate}
 * （见 {@code docs/架构落地-目标形态.md} §I5 记的那条旁路）：QQ 回复与固定汇报走的就是这条路，
 * 于是「插件越不了这条线」当时并不成立。接上这个端口之后，内核给出的否决票对插件发出去的每一条消息
 * 都有效，而且插件无法撤销它。
 *
 * <p>注意这里**只有否决，没有确认**：插件自己的确认状态机（{@code ActionLoop} 的 confirm/掌握度、
 * 界面上的「确认发送」）就是它那一次点头；内核在这里唯一的权力是「不许」。
 */
@FunctionalInterface
public interface Guard {

    /**
     * 问内核这一步能不能做。
     *
     * @param tool      工具名（与插件自己注册/使用的一致）
     * @param arguments 这一步的原始参数文本
     * @return {@code null} 表示内核不否决；否则是内核给出的拒绝原因（原样展示给用户，不改写、不吞掉）
     */
    String refuse(String tool, String arguments) throws Exception;

    /** 没有接门的上下文：永远不否决。{@link ExtensionContext#guard()} 的默认值就是它。 */
    Guard NONE = (tool, arguments) -> null;
}
