package life.spf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 「完全放开」开关：写文件和跑命令不再逐次询问。
 *
 * <p>它放开的只有**审批**，两条更硬的约束照旧：
 * <ul>
 *   <li>{@link life.spf.agent.Gate} 的硬红线（强推、删根、跳过校验等）在判定里先跑，
 *       开了完全放开也照样拒绝——那是代码里的地板，不是提示。</li>
 *   <li>{@link life.spf.selfdev.SelfGuard} 的「本体只读」是另一层，智能体仍然只能写
 *       {@code workflows/} 和 {@code extensions/}。</li>
 * </ul>
 *
 * <p>状态存在数据目录里的一个小文件里，读写都是一行文本，所以切换立刻生效、重启后仍然有效。
 * 刻意不放进数据库：它决定的是「谁有权限」，不该和对话数据混在一起。
 */
final class AccessMode {
    private static final String FILE = "access-mode.txt";
    static final String FULL = "full";
    static final String APPROVE = "approve";

    private final Path file;

    AccessMode(Path dataDirectory) {
        this.file = dataDirectory.resolve(FILE);
    }

    /** 当前是否完全放开。读不到文件就当作「需要审批」——安全方向默认。 */
    boolean full() {
        try {
            if (!Files.isRegularFile(file)) return false;
            return FULL.equalsIgnoreCase(Files.readString(file, StandardCharsets.UTF_8).strip());
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** 切换模式，返回切换后的状态。 */
    boolean set(boolean full) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, full ? FULL : APPROVE, StandardCharsets.UTF_8);
        return full;
    }

    String describe() {
        return full() ? FULL : APPROVE;
    }
}
