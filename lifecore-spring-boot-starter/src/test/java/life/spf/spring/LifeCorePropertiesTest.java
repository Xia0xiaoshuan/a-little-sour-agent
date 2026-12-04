package life.spf.spring;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 这两个目录的解析必须完全不依赖 Spring 的资源解析。
 *
 * <p>回归的是这样一次事故：{@code lifecore.workspace: .} 交给 Spring 绑定成 {@link Path} 时，
 * 被当成 classpath 资源解析，打成可执行 jar 后落到 {@code tomcat-docbase.<端口>.<随机数>}，
 * 智能体的工作区围栏因此圈错目录，而且应用照常启动、配置看上去也对。
 */
class LifeCorePropertiesTest {

    private static final Path CWD = Path.of(System.getProperty("user.dir")).normalize();

    @Test
    void 留空时用默认值且落在应用工作目录下() {
        var properties = new LifeCoreProperties(null, null, null, null, false, null, null);
        assertEquals(CWD.resolve(".lifetwin"), properties.dataPath());
        assertEquals(CWD, properties.workspacePath());
    }

    @Test
    void 点号表示当前工作目录而不是别的什么目录() {
        var properties = new LifeCoreProperties(".", ".", null, null, false, null, null);
        assertEquals(CWD, properties.workspacePath());
        assertEquals(CWD, properties.dataPath());
    }

    @Test
    void 相对路径相对工作目录解析() {
        var properties = new LifeCoreProperties("./target/data", "target", null, null, false, null, null);
        assertEquals(CWD.resolve("target/data"), properties.dataPath());
        assertEquals(CWD.resolve("target"), properties.workspacePath());
    }

    @Test
    void 绝对路径原样保留() {
        var absolute = CWD.resolve("somewhere/else").toAbsolutePath();
        var properties = new LifeCoreProperties(absolute.toString(), absolute.toString(),
            null, null, false, null, null);
        assertEquals(absolute.normalize(), properties.dataPath());
        assertEquals(absolute.normalize(), properties.workspacePath());
    }

    @Test
    void 首尾空白会被去掉() {
        var properties = new LifeCoreProperties("  target  ", "  .  ", null, null, false, null, null);
        assertEquals(CWD.resolve("target"), properties.dataPath());
        assertEquals(CWD, properties.workspacePath());
    }

    @Test
    void 预算下界仍然有校验() {
        assertThrows(IllegalArgumentException.class,
            () -> new LifeCoreProperties.Limits(0, null, null));
        assertThrows(IllegalArgumentException.class,
            () -> new LifeCoreProperties.Limits(null, -1, null));
        assertThrows(IllegalArgumentException.class,
            () -> new LifeCoreProperties.Limits(null, null, 10));
    }
}
