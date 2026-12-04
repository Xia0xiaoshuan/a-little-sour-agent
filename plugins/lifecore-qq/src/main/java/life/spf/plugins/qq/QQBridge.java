package life.spf.plugins.qq;

import java.util.List;

/**
 * QQ 桥接端口：只保留「问桥」的两件事——这条消息原本来自哪个会话、这位好友最近的私聊记录。
 *
 * <p>为什么单独抽成一个端口：{@link QQExtension} 的路由要先现场核实「原会话没变」才肯发消息，
 * 而这件事只有真桥（NapCat 的 {@code /get_msg}）答得上来。抽成窄端口之后，用例能拿假桥验证
 * 「会话变了就一个字都不发」，不必真的起一个 NapCat、也不必改环境变量。
 *
 * <p>发消息走的是另一条路 {@link QQTools.Sender}（那条路在本体的风险门后面），
 * {@link OneBotSender} 同时实现两者：它们本来就是同一个桥的两种用法。
 */
interface QQBridge {
    /** 这条消息原本来自哪个会话（群或私聊）。 */
    OneBotSender.Destination destination(long messageId) throws Exception;

    /** 这位好友最近的私聊记录；桥答不上来就抛异常，调用方降级到本地已有样例。 */
    List<OneBotSender.Line> privateHistory(String peer) throws Exception;
}
