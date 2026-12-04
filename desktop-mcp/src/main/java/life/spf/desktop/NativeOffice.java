package life.spf.desktop;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

final class NativeOffice {
    private NativeOffice() {}

    static String invoke(String resource,Map<String,String> arguments) throws Exception {
        String script;
        try (var input = NativeOffice.class.getResourceAsStream(resource)) {
            script = new String(Objects.requireNonNull(input).readAllBytes(),StandardCharsets.UTF_8);
        }
        var shell = Path.of(System.getenv("SystemRoot"),"System32","WindowsPowerShell","v1.0","powershell.exe");
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        var builder = new ProcessBuilder(shell.toString(),"-NoProfile","-NonInteractive","-WindowStyle","Hidden","-EncodedCommand",encoded);
        builder.environment().putAll(arguments);
        // Child diagnostics may contain Office document text. Keep them off the protocol streams.
        Path result = Files.createTempFile("lifetwin-office-result-", ".txt");
        try {
            builder.redirectOutput(result.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            var process = builder.start();
            try {
                if (!process.waitFor(90,TimeUnit.SECONDS)) throw new IllegalStateException("Office operation timed out");
                if (process.exitValue()!=0) throw new IllegalStateException("Office operation failed");
                return Files.readString(result).strip();
            } finally {
                if (process.isAlive()) process.destroyForcibly().waitFor();
            }
        } finally { Files.deleteIfExists(result); }
    }
}
