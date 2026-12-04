package life.spf;

import life.spf.ext.Extension;
import life.spf.ext.ExtensionContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 命令该走哪条路：本体自己处理，还是交给渠道插件。
 *
 * <p>这条分界线错过一次就很难看出来：{@code qq} 曾经还留在内核的 {@link LifeTwin} 内置名单里，
 * 而内核侧的 QQ 分支已经删了，于是 {@code qq listen . 5701} 既没被插件接住、也没有内核对得上，
 * 最后掉进「把 args[1] 当项目目录」的分支，报 {@code NoSuchFileException: ...\listen}。
 * 所以这里钉住两件事：{@code qq} 不是内置命令；而且它真的会被交给插件。
 */
class LifeTwinCommandRoutingTest {
    @TempDir Path root;

    @Test void qqIsNotABuiltinCommandAnyMore() {
        assertTrue(LifeTwin.askPluginsFirst("qq"),
            "qq 必须留给插件：内核里已经没有 QQ 分支了，留在内置名单里插件永远收不到命令");
        assertTrue(LifeTwin.askPluginsFirst("probe"), "插件自定义命令也要先问插件");
    }

    @Test void builtinCommandsAreNotStolenByPlugins() {
        for (String builtin : List.of("workbench", "help", "agent", "tree")) {
            assertFalse(LifeTwin.askPluginsFirst(builtin), builtin + " 是内置命令，插件不该先拿到它");
        }
    }

    @Test void qqCommandIsHandedToThePluginAsIs() throws Exception {
        Path pluginRoot = pluginRootClaimingQQ();
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("routing"))) {
            StubQQ.seen.clear();
            assertTrue(LifeTwin.extensionCommand(new String[]{"qq", "listen", ".", "5701"},
                    root.resolve("data"), memory, pluginRoot),
                "插件接住了 qq，本体就不该再往下走到「把 listen 当项目目录」");
            assertEquals(List.of("qq", "listen", ".", "5701"), StubQQ.seen.getFirst(),
                "插件要拿到整条命令（包括开头的 qq），少一个元素每条分支都会错位一格");
        }
    }

    @Test void aCommandThePluginDoesNotClaimIsNotSwallowed() throws Exception {
        Path pluginRoot = pluginRootClaimingQQ();
        try (var memory = new Memory("jdbc:h2:file:" + root.resolve("routing2"))) {
            assertFalse(LifeTwin.extensionCommand(new String[]{"probe", "a"}, root.resolve("data"), memory, pluginRoot),
                "插件没接的命令要还回本体，本体才能给出「没有这个命令」");
        }
    }

    /** 造一个只认 {@code qq} 的假插件（真 jar + SPI 声明，走的是和真插件一样的装载路径）。 */
    private Path pluginRootClaimingQQ() throws Exception {
        Path lib = Files.createDirectories(root.resolve("extensions/lib"));
        Path jar = lib.resolve("stub-qq.jar");
        if (!Files.exists(jar)) {
            try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
                out.putNextEntry(new java.util.jar.JarEntry(
                    "META-INF/services/" + Extension.class.getName()));
                out.write(StubQQ.class.getName().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return root.resolve("extensions");
    }

    /** 假插件：记下收到的命令，只接 {@code qq}。 */
    public static final class StubQQ implements Extension {
        static final List<List<String>> seen = new ArrayList<>();

        @Override public String id() { return "qq"; }
        @Override public String name() { return "qq"; }
        @Override public void start(ExtensionContext context) { }

        @Override public boolean command(String[] args) {
            if (args == null || args.length == 0 || !"qq".equals(args[0])) return false;
            seen.add(List.of(args));
            return true;
        }
    }
}
