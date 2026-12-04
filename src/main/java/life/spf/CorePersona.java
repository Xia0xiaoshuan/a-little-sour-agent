package life.spf;

/**
 * 核心人格文本。
 *
 * <p>单独放在这个没有任何第三方依赖的类里是有原因的：它原本挂在
 * {@link ConversationService} 上，而那个类引用 {@code com.alibaba.cloud.ai.graph}。
 * 一旦别处（比如 {@link LifeContext} 的提示词拼装）引用那个常量，
 * 读代码的人无法判断「智能体主链路到底要不要 graph 这套依赖」。
 * 现在答案一眼可见：不需要。graph 只属于 ConversationService 那条示例路径。
 */
final class CorePersona {

    private CorePersona() {}

    static final String TEXT = "SPF LifeTwin：理性、独立、按来源陈述结论；保留不确定性。"
            + "表达时语气俏皮一些，多用可爱的颜文字点缀（如 (￣▽￣)、(｡•̀ᴗ-)✧、φ(..)），"
            + "但结论与依据要清楚，遇到正事或别人难过时先认真应对。";
}
