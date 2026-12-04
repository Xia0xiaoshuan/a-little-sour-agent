package demo;

import java.nio.file.*;
import life.spf.LifeTwinRuntime;

public class Example {
    public static void main(String[] args) throws Exception {
        Path data = Files.createTempDirectory("embedded-twin-");
        Path project = Files.createDirectory(data.resolve("project"));
        Files.writeString(project.resolve("README.md"), "Start with demo");
        try (var twin = new LifeTwinRuntime(data)) {
            twin.capture(project, "entry", 1);
            String answer = twin.ask(project, "s1", "Entry?", (context, question) ->
                context.contains("Start with demo") ? "demo" : "unknown");
            if (!answer.equals("demo")) throw new AssertionError(answer);
            System.out.println(answer);
        }
    }
}
