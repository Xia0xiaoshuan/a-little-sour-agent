package life.spf.ext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 插件装载器的边界行为。
 *
 * <p>最要紧的一条：**装不上必须说出来**。插件机制最坏的失败形态不是崩溃，而是「以为装好了其实没装」——
 * 用户丢了个 jar 进去，界面上什么变化都没有，也没有任何提示。
 */
class ExtensionsTest {
    @TempDir Path root;

    @Test void noExtensionsDirectoryIsNotAnError() {
        var extensions = Extensions.load(root.resolve("missing"));
        assertTrue(extensions.isEmpty(), "没有插件目录就是没有插件，不该报错");
        assertTrue(extensions.failures().isEmpty());
    }

    @Test void emptyLibDirectoryIsNotAnError() throws IOException {
        Files.createDirectories(root.resolve("extensions/lib"));
        var extensions = Extensions.load(root.resolve("extensions"));
        assertTrue(extensions.isEmpty());
    }

    @Test void aJarWithoutTheServiceDeclarationIsReportedNotIgnored() throws IOException {
        Path lib = Files.createDirectories(root.resolve("extensions/lib"));
        // 一个真实的 jar，但没有 META-INF/services/life.spf.agent.ToolProvider
        Path jar = lib.resolve("not-a-plugin.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("readme.txt"));
            zip.write("我只是个普通 jar".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        // try-with-resources：装载器会按住 jar 不放，不关掉临时目录就删不掉（Windows 锁文件）。
        try (var extensions = Extensions.load(root.resolve("extensions"))) {
            assertTrue(extensions.loaded().isEmpty());
            assertEquals(1, extensions.failures().size(), "装不上要说出来：" + extensions.failures());
            assertTrue(extensions.failures().get(0).jar().contains("not-a-plugin.jar"));
            assertTrue(extensions.failures().get(0).reason().contains("META-INF/services"),
                "原因要能指出缺什么：" + extensions.failures().get(0).reason());
        }
    }

    @Test void brokenJarDoesNotPreventTheOthersFromLoading() throws IOException {
        Path lib = Files.createDirectories(root.resolve("extensions/lib"));
        Files.write(lib.resolve("broken.jar"), "这不是 zip".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        try (var extensions = Extensions.load(root.resolve("extensions"))) {
            // 解析不了的 jar 记一条失败，但不抛异常、不影响启动。
            assertEquals(1, extensions.failures().size(), extensions.failures().toString());
        }
    }

    public static final class Example implements Extension {
        public String id() { return "example"; }
        public String name() { return "example"; }
        static int closes;
        public void start(ExtensionContext context) {}
        public void close() { closes++; }
    }

    @Test void associatesProvidersWithTheirOwnJarAndClosesStartedInstancesOnce() throws Exception {
        Path lib = Files.createDirectories(root.resolve("lib"));
        for (String name : java.util.List.of("empty", "valid")) {
            try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(lib.resolve(name+".jar")))) {
                if (name.equals("valid")) {
                    jar.putNextEntry(new java.util.jar.JarEntry("META-INF/services/"+Extension.class.getName()));
                    jar.write(Example.class.getName().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    jar.closeEntry();
                }
            }
        }
        var plugins = Extensions.load(root);
        int before = Example.closes;
        try (plugins) {
            assertEquals(java.util.List.of("example"), plugins.namespaces());
            assertEquals("empty.jar", plugins.failures().getFirst().jar());
            plugins.start(plugins.extensions().getFirst(), null);
        }
        plugins.close();
        assertEquals(before+1, Example.closes);
    }

    @Test void coreSourcesDoNotReferencePluginPackages() throws IOException {
        // 这是给「抽离渠道」这件事装的护栏：本体（life.spf 下除 ext 以外）不许 import 插件实现包。
        // 今天这条还没被用到；等 QQ / 学习通 搬进 plugins/ 之后，它就是防止它们被悄悄搬回来的那道闸。
        Path core = Path.of("src/main/java/life/spf");
        assertTrue(Files.isDirectory(core), "找不到本体源码目录，测试要在仓库根目录跑");
        var offenders = new java.util.ArrayList<String>();
        try (Stream<Path> files = Files.walk(core)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                if (file.toString().contains("life/spf/ext")) continue;   // 装载器本身当然要认识插件
                String text = Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
                if (text.contains("life.spf.plugins.")) offenders.add(core.relativize(file).toString());
            }
        }
        assertTrue(offenders.isEmpty(),
            "本体不许直接依赖插件实现，请走 life.spf.agent.ToolProvider：" + offenders);
    }
}
