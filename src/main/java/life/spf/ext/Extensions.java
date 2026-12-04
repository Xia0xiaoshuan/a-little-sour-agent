package life.spf.ext;

import life.spf.agent.ToolProvider;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

/**
 * 插件装载器：`extensions/lib/*.jar` 里丢一个 jar，能力就长出来。
 *
 * <p>本体（`life.spf` 下除了 {@code ext} 之外的东西）是固定的：风险门、本体只读、上下文压缩、
 * 记忆与待办、工具注册表——这些决定「它守不守规矩」，不该为了某个渠道去改。
 * 而 QQ、学习通这类**具体渠道**是可变的部分：它们的依赖、协议、失效节奏都不一样，
 * 混在本体里只会让本体越来越难改，也让「本体只读」这条自保规则越来越难解释。
 *
 * <p>所以插件就两件事：实现 {@link ToolProvider} 注册工具；把 jar 放进 `extensions/lib/`。
 * 不需要改配置、不需要重启代码、不需要碰本体。装坏了最坏情况是那个能力不在——而不是整个助手起不来。
 *
 * <p>三条刻意的克制：
 * <ul>
 *   <li><b>装载失败要说出来。</b>{@link #errors()} 会带原因，界面能显示「哪个 jar 装不上、为什么」。
 *       悄悄失败等于让用户以为插件生效了。</li>
 *   <li><b>一个坏插件不拖垮整体。</b>单个 jar 抛异常只记一条错误，其余照常加载。</li>
 *   <li><b>插件拿不到特权。</b>它们注册的工具照样声明风险级别、照样过同一道门、
 *       照样能被角色白名单挡掉——插件不是后门。</li>
 * </ul>
 */
public final class Extensions implements AutoCloseable {
    /** 一个装好的插件。 */
    public record Loaded(String jar, List<ToolProvider> providers, List<Extension> extensions) { }

    /** 一个装不上的 jar 以及原因。 */
    public record Failure(String jar, String reason) { }

    private final Path libDir;
    private final List<Loaded> loaded = new ArrayList<>();
    private final List<Failure> failures = new ArrayList<>();
    private final List<URLClassLoader> loaders = new ArrayList<>();
    private final List<Extension> started = new ArrayList<>();

    private Extensions(Path libDir) {
        this.libDir = libDir;
    }

    /** 扫描并装载。目录不存在就是「没有插件」，不是错误。 */
    public static Extensions load(Path extensionsDir) {
        var extensions = new Extensions(extensionsDir == null ? null : extensionsDir.resolve("lib"));
        extensions.scan();
        return extensions;
    }

    private void scan() {
        if (libDir == null || !Files.isDirectory(libDir)) return;
        List<Path> jars;
        try (var files = Files.list(libDir)) {
            jars = files.filter(path -> path.getFileName().toString().toLowerCase(java.util.Locale.ROOT)
                    .endsWith(".jar"))
                .sorted()
                .toList();
        } catch (IOException unreadable) {
            failures.add(new Failure(libDir.toString(), "读不到插件目录：" + unreadable.getMessage()));
            return;
        }
        if (jars.isEmpty()) return;
        for (Path jar : jars) {
            try {
                var loader = new URLClassLoader(new URL[]{jar.toUri().toURL()}, Extensions.class.getClassLoader()) {
                    @Override public java.util.Enumeration<URL> getResources(String name) throws IOException {
                        // SPI descriptors belong to this jar. API classes still come from the host.
                        if (name.equals("META-INF/services/" + ToolProvider.class.getName())
                                || name.equals("META-INF/services/" + Extension.class.getName()))
                            return findResources(name);
                        return super.getResources(name);
                    }
                };
                loaders.add(loader);
                var providers = new ArrayList<ToolProvider>();
                var extensions = new ArrayList<Extension>();
                for (var provider : ServiceLoader.load(ToolProvider.class, loader)) {
                    String namespace = provider.namespace();
                    if (namespace == null || namespace.isBlank()) {
                        failures.add(new Failure(jar.getFileName().toString(), "插件的 namespace 为空"));
                        continue;
                    }
                    providers.add(provider);
                }
                for (var extension : ServiceLoader.load(Extension.class, loader)) {
                    if (extension.id() == null || !extension.id().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")) {
                        failures.add(new Failure(jar.getFileName().toString(), "插件 id 不是有效的目录名"));
                        continue;
                    }
                    extensions.add(extension);
                }
                if (providers.isEmpty() && extensions.isEmpty()) {
                    failures.add(new Failure(jar.getFileName().toString(),
                        "jar 里既没有声明 " + ToolProvider.class.getName()
                            + " 也没有 " + Extension.class.getName()
                            + "（META-INF/services 下缺对应文件）"));
                } else {
                    loaded.add(new Loaded(jar.getFileName().toString(), List.copyOf(providers),
                        List.copyOf(extensions)));
                }
            } catch (Throwable broken) {
                // NoClassDefFoundError 之类也在内：一个插件不该因为它自己的依赖缺失拖垮整体。
                failures.add(new Failure(jar.getFileName().toString(),
                    broken.getClass().getSimpleName() + " " + broken.getMessage()));
            }
        }
    }

    public List<Loaded> loaded() { return List.copyOf(loaded); }

    public List<Failure> failures() { return List.copyOf(failures); }

    public boolean isEmpty() { return loaded.isEmpty() && failures.isEmpty(); }

    /**
     * 放开插件 jar 的文件句柄。
     *
     * <p>Windows 会锁住被类加载器打开的 jar：不关掉它，用户删不掉 extensions/lib 里的包，
     * 测试也删不掉临时目录。进程退出时该关就关；只是别指望关掉之后还能再懒加载新的类。
     */
    @Override public void close() {
        for (var extension : started.reversed()) {
            try { extension.close(); }
            catch (Exception | LinkageError failure) {
                System.getLogger(Extensions.class.getName()).log(System.Logger.Level.WARNING,
                    "关闭插件失败：" + extension.id(), failure);
            }
        }
        started.clear();
        for (var loader : loaders) {
            try { loader.close(); }
            catch (IOException failure) {
                System.getLogger(Extensions.class.getName()).log(System.Logger.Level.WARNING,
                    "关闭插件加载器失败", failure);
            }
        }
        loaders.clear();
    }

    public void start(Extension extension, ExtensionContext context) throws Exception {
        started.add(extension);
        extension.start(context);
    }

    /** 装好的插件名（namespace），给界面和日志用。 */
    /** 装好的渠道插件，按装载顺序。 */
    public List<Extension> extensions() {
        var out = new ArrayList<Extension>();
        for (var entry : loaded) out.addAll(entry.extensions());
        return out;
    }

    public List<String> namespaces() {
        var out = new ArrayList<String>();
        for (var entry : loaded) {
            for (var provider : entry.providers()) out.add(provider.namespace());
            for (var extension : entry.extensions()) out.add(extension.id());
        }
        return out;
    }
}
