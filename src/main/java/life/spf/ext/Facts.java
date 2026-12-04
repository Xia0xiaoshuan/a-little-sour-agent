package life.spf.ext;

import java.util.List;
import java.util.Optional;

/**
 * 插件能用的一小块记忆接口。
 *
 * <p>为什么不直接把 {@code Memory} 交给插件：那是本体的内部类型（包内可见），
 * 而且它有 40 多个方法——把整张桌子推给插件，等于让插件和本体的实现细节永久绑死。
 * 插件能记一条、查当前事实、读最新一条。
 */
public interface Facts {
    /**
     * 一条当前有效的事实。
     *
     * @param origin 谁写的、因何而来（例如 {@code local user}、{@code ext:qq}、
     *               {@code message:qq}）。渠道要能分辨「这条是我自己刚存进去的」，
     *               否则会拿自己写下的话去印证自己，形成正反馈。
     */
    record Entry(String subject, String body, String kind, String origin) {
        /** 老调用方只关心主题、正文、种类。 */
        public Entry(String subject, String body, String kind) { this(subject, body, kind, null); }
    }

    /** 记一条事实，返回新版本号。同 subject 再写就是新版本，历史留着可回溯。 */
    default int remember(String subject, String body, String kind) throws Exception {
        return remember(subject, body, kind, null);
    }

    /**
     * 记一条事实，并说明来源。
     *
     * <p>来源不是装饰：{@code message:qq} 开头的任务不会被当作用户自己的记忆去印证新消息
     * （否则一条群消息生成任务、任务又反过来印证下一条群消息，任务池会被自己的回声塞满）。
     *
     * @param origin 来源标记；为 null 时由内核填默认值
     */
    int remember(String subject, String body, String kind, String origin) throws Exception;

    /** 按 subject 前缀列出当前有效的事实，形如 {@code subject: body}。 */
    List<String> recall(String prefix) throws Exception;

    /** 读取指定前缀下当前事实的快照。空前缀匹配所有主题。 */
    List<Entry> recallEntries(String prefix) throws Exception;

    /** 某个 subject 当前的正文字；没有就是 empty。 */
    Optional<String> latest(String subject) throws Exception;
}
