package life.spf.ext;

import life.spf.agent.ToolRegistry;

import java.nio.file.Path;
import java.util.List;

/**
 * 插件能碰到的东西，只有这些。
 *
 * <p>为什么要有这个接口，而不是让插件直接用本体的类：本体里很多类型是包内可见的
 * （{@code Memory}、{@code Coursework}…），插件一旦搬出包就编不过。
 * 更根本的是——**插件不该有能力改本体**。给它一个窄接口，等于把「能碰什么」写成代码，
 * 和其它安全约束一个思路：不是提醒插件守规矩，而是让它够不着。
 *
 * <p>插件拿到的是：自己的数据目录、项目目录、记忆读写、收件箱、对话上下文、工具注册表、以及日志。
 * 没有风险门、没有本体文件写权限、没有绕过审批的途径——那些留在本体里。
 * 风险门只以 {@link Guard} 这个单向端口露面：插件问不到「判成什么」，只问得到「内核否决吗」，
 * 于是拿不到判定权，也无法把自己否决掉的一步放回来。
 */
public interface ExtensionContext {
    /** 一条对话轮次。插件只读得到「谁说了什么」，读不到工具调用细节。 */
    record Turn(String role, String content) { }

    /** 插件自己的命名空间，用来分隔数据文件与日志。 */
    String namespace();

    /** 数据目录（通常 {@code .lifetwin/<namespace>}），插件可自由读写。 */
    Path dataDirectory();

    /** 用户当前指向的项目目录。 */
    Path project();

    /** 本项目的记忆作用域。写入的事实会和对话共享，因此也进提示词。 */
    String scope();

    /** 记忆读写。插件记的东西和智能体记的是同一套，用户在一处就能看到。 */
    Facts facts();

    /**
     * 收件箱。渠道负责「怎么收到」，去重与状态流转由内核统一负责。
     *
     * <p>为什么收件归内核：同一个外部 id 重复投递算不算两条、已处理的会不会再冒出来，
     * 这是跨渠道的正确性问题；各插件各写一遍，等于每个渠道各错一遍。
     */
    Inbox inbox();

    /**
     * 共享存储 owner：插件要写自己那几张表（草稿、措辞样例、聊天历史…）时用它。
     *
     * <p>为什么给这个而不是让插件自己开连接：一个数据目录在一个进程里只该有一个 owner。
     * 插件原来各自 {@code DriverManager.getConnection} 开到同一个 H2 文件上，两边互不知道对方的锁，
     * {@code autoCommit} 和事务边界也就互不可见。
     *
     * <p>用法有一条硬要求：拿 {@link Store#connection()} 之前必须 {@code synchronized (store)}——
     * 那个对象就是锁本身，实现会检查持有监视器。
     *
     * <p>**这不是安全边界**：单用户本地进程里插件与宿主共享 JVM 是既定事实。它挡误用，不挡恶意。
     */
    default Store database() {
        throw new UnsupportedOperationException("当前上下文没有共享存储");
    }

    /** 注册工具。注册进去的工具照样声明风险级别、过同一道风险门、可被角色白名单挡掉。 */
    ToolRegistry registry();

    /**
     * 内核风险门的窄端口。插件自己驱动执行（例如 {@code ActionLoop}）时**必须**把它接上：
     * 内核否决的动作，插件不许跑。
     *
     * <p>为什么给的是 {@link Guard} 而不是 Gate 本身：插件拿不到判定结论，也就没有东西可以自证；
     * 它只能问「内核否决吗」，然后照办。这正是「判定只有一个出口」在插件边界上的样子。
     *
     * <p>默认实现不否决，是为了让没有内核风险门的上下文（用例、离线工具）照旧能起来；
     * 内核自己的 {@code CoreExtensionContext} 交出的永远是接在内核 Gate 上的那一个。
     */
    default Guard guard() { return Guard.NONE; }

    /**
     * 主人设的表达风格提示；没人设时是空串。
     *
     * <p>渠道替主人对外说话，措辞该和本体的助理一致。风格只影响措辞，不改变事实。
     */
    default String personaVoice() { return ""; }

    /**
     * 本作用域下某个会话最近的对话轮次，按时间正序。
     *
     * <p>只给「这个会话自己的」历史：两个人各自私聊助理，两条会话不能互相看见。
     *
     * @param budgetChars 草稿上下文的字符预算，超出即截断
     */
    default List<Turn> transcript(String session, int budgetChars) { return List.of(); }

    /**
     * 让本体的模型写一段文字。
     *
     * <p>为什么不给插件 OpenAI 客户端：模型选择、密钥、超时、计费口径都在本体里，插件只该说
     * 「用这段话当输入、按这个要求写」，不该自己去连外部服务。**这个端口只产出文本**——
     * 它不执行任何动作、不碰工具、发不发出去仍由人确认。
     *
     * @param modelId   前端选中的模型 id；为空时本体用默认模型
     * @param input     给模型的输入（原始材料）
     * @param instruction 要它写什么
     */
    default String compose(String modelId, String input, String instruction) throws Exception {
        throw new UnsupportedOperationException("当前进程没有可用的模型");
    }

    /** 记一条日志；界面与终端都能看到。 */
    void log(System.Logger.Level level, String message);

    default void info(String message) { log(System.Logger.Level.INFO, message); }

    default void warn(String message) { log(System.Logger.Level.WARNING, message); }
}
