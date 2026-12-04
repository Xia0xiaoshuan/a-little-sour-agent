package life.spf.ext;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 存储 owner 的窄端口：一个数据目录在一个进程里只有一个这样的对象。
 *
 * <p>为什么要有这个端口：{@code Memory}、收件表、草稿、草稿队列、掌握度、定时任务原来各开一条
 * {@code DriverManager.getConnection}——同一个 H2 文件十几个 owner，谁也不知道别人握着什么状态。
 * 现在 owner 只有一处，其它组件（包括渠道插件）都是它的**客户端**。
 *
 * <p>两条硬约束，都是给人看的、也都被实现检查：
 * <ol>
 *   <li><b>锁的对象就是资源的对象。</b>要拿 {@link #connection()} 之前必须
 *       {@code synchronized (store)}——实现会检查持有监视器，拿不到就抛异常。
 *       于是「锁我做写入的那张表所属的对象」不再是一句自觉的约定。</li>
 *   <li><b>事务边界在 owner 内部。</b>{@code autoCommit} 是 owner 的私有状态；
 *       {@link #transaction(Change)} 在整个事务期间独占监视器，别人的写入不会混进来
 *       （原来共享连接上翻 {@code autoCommit} 的后果是：A 的事务会连 B 的写入一起提交或丢弃）。</li>
 * </ol>
 *
 * <p>回调里可以再调一次 {@link #transaction(Change)}：已经在外层事务里时会直接并入外层，
 * 不会自己提交半截。
 */
public interface Store extends AutoCloseable {

    /** 一个事务体。抛异常 = 回滚。 */
    @FunctionalInterface
    interface Change {
        void apply() throws Exception;
    }

    /**
     * 共享连接。**调用方必须持有本对象的监视器**（{@code synchronized (store)}），否则抛
     * {@link IllegalStateException}——这是一条被检查的纪律，不是注释里的建议。
     */
    Connection connection();

    /**
     * 在一个独占事务里执行 {@code change}。
     *
     * <p>整个事务期间持有本对象的监视器：别的线程既拿不到连接，也不会把自己的写入
     * 混进这次提交（P-08 的修法）。
     */
    void transaction(Change change) throws Exception;

    /** 这个库现在是第几版（{@code schema_version} 的最大值）；空库是 0。 */
    int schemaVersion();

    /** 关闭 owner。重复调用是安全的。 */
    @Override void close() throws SQLException;
}
