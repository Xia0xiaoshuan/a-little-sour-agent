package life.spf;

import java.io.IOException;
import java.io.Reader;

/**
 * 子进程输出的有上限收集器：**永远读到 EOF，只留前 N 个字符**。
 *
 * <p>为什么必须读到 EOF：不读就等于让管道写满。管道一满，子进程就阻塞在自己的 {@code write} 上，
 * 于是一条「输出很多但立刻结束」的普通命令会一直挂到 {@code timeout_seconds}（默认 180 s，上限 900 s）——
 * 用户看到的是「命令卡住了」，而不是「输出被截断了」（P-10）。
 *
 * <p>为什么要有锁：pump 线程写、主线程读（超时那条路要在 pump 还没结束时就取一部分出来看）。
 * 原来那个裸 {@code StringBuilder} 是跨线程共享的，可能读到半截字符串，甚至抛越界。
 *
 * <p>为什么还要留标记：只留前 N 个字符看起来和完整输出一样，事后没人能解释「它为什么没看见后面的报错」
 * ——与 {@code onCompacted} 那条「有损必须可见」是同一个道理。
 */
public final class CappedOutput {
    /** 截断标记。谁截的都想让用户看见同一句话，所以只有这一份。 */
    public static final String TRUNCATED = "\n…(输出已截断)";

    private final int limit;
    private final StringBuilder kept;
    private boolean truncated;

    public CappedOutput(int limit) {
        if (limit < 0) throw new IllegalArgumentException("输出上限不能是负数");
        this.limit = limit;
        // 预分配不超过上限，免得一个 20000 的 StringBuilder 为了两行输出先占满内存。
        this.kept = new StringBuilder(Math.min(limit, 8192));
    }

    /** 把读到的一块字符里装得下的部分留下，其余丢弃；丢弃过就把「截断」记下来。 */
    public synchronized void accept(char[] buffer, int length) {
        if (length <= 0) return;
        int room = limit - kept.length();
        if (room > 0) kept.append(buffer, 0, Math.min(length, room));
        if (length > room) truncated = true;
    }

    /** 留给用户看的文本：被截断过就在末尾带上标记。读的时候拿到的一定是完整字符。 */
    public synchronized String text() {
        return truncated ? kept + TRUNCATED : kept.toString();
    }

    public synchronized boolean truncated() { return truncated; }

    /**
     * 把 reader 一直读到 EOF，读到的都交给 {@code sink}。
     *
     * <p>异常只可能是「进程被强制结束后管道断了」，不往外抛：已经读到的就是全部证据。
     */
    public static void drain(Reader reader, CappedOutput sink) {
        var buffer = new char[8192];
        try (reader) {
            int n;
            while ((n = reader.read(buffer)) != -1) sink.accept(buffer, n);
        } catch (IOException ignored) {
            // 管道断了（进程被杀）不是错误。
        }
    }
}
