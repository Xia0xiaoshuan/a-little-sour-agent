package life.spf.desktop;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import java.nio.file.Path;

@SpringBootApplication
public class DesktopServer {
    public static void main(String[] args) throws Exception {
        var eof = new java.util.concurrent.CountDownLatch(1);
        System.setIn(new java.io.FilterInputStream(System.in) {
            private int observe(int count) {
                if (count < 0) eof.countDown();
                return count;
            }
            @Override public int read() throws java.io.IOException { return observe(super.read()); }
            @Override public int read(byte[] bytes,int offset,int length) throws java.io.IOException {
                return observe(super.read(bytes,offset,length));
            }
        });
        try (var context = SpringApplication.run(DesktopServer.class,args)) { eof.await(); }
    }

    @Bean ToolCallbackProvider desktopTools() throws Exception {
        String directory = System.getenv("LIFETWIN_DESKTOP_ROOT");
        if (directory == null || directory.isBlank()) throw new IllegalArgumentException("Set LIFETWIN_DESKTOP_ROOT to a dedicated output directory");
        var root = Path.of(directory);
        var provider = MethodToolCallbackProvider.builder().toolObjects(new DesktopTools(root)).build();
        var ledger = root.toRealPath().resolve(".desktop-audit.tsv");
        return ToolCallbackProvider.from(java.util.Arrays.stream(provider.getToolCallbacks())
            .map(tool -> new AuditedTool(tool,ledger)).toList());
    }
}
