package life.spf.ext;

/**
 * 一个渠道插件（QQ、学习通之类）。
 *
 * <p>和 {@link life.spf.agent.ToolProvider} 的区别：ToolProvider 只能注册工具；
 * Extension 还能提供**自己的命令行**和**自己的 HTTP 路由**——因为一个渠道不只是几个工具，
 * 它有自己的事件循环（{@code qq listen}）、自己的表、自己的界面接口。
 * 这些全都留在插件里，本体不知道它们是 QQ 还是别的什么。
 *
 * <p>三条约定：
 * <ul>
 *   <li>{@link #start} 里做的初始化必须能被 {@link #close} 收回去。</li>
 *   <li>插件抛异常只影响自己：装载器会记一条错误并继续。</li>
 *   <li>插件不实现任何安全判定——风险门、审批、本体只读都在本体里，插件绕不过去。</li>
 * </ul>
 */
public interface Extension {
    /** 短 id，同时是数据目录名和路由前缀，例如 {@code qq}。 */
    String id();

    /** 界面上显示的名字。 */
    String name();

    /** 初始化：注册工具、开表、起后台线程等。 */
    void start(ExtensionContext context) throws Exception;

    /**
     * 这个插件要不要接住一条命令（例如 {@code qq listen .} 里的 {@code qq}）。
     *
     * @return 接住了返回 true，本体就不再自己处理这条命令
     */
    default boolean command(String[] args) throws Exception { return false; }

    /**
     * 这个插件要不要接住一条 HTTP 路由。
     *
     * <p>路径形如 {@code /api/ext/qq/draft}；插件只需匹配自己那一段。
     *
     * @return 接住了返回 true
     */
    default boolean route(String path, String method, byte[] body, RouteReply reply) throws Exception {
        return false;
    }

    /** 插件写响应用的回调。 */
    @FunctionalInterface
    interface RouteReply {
        void send(int status, String contentType, byte[] body) throws java.io.IOException;
    }

    /** 关闭：释放文件句柄、停线程、关连接。 */
    default void close() throws Exception { }
}
