package life.spf;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class JavaSymbolsTest {
    @TempDir Path root;
    @Test void refreshesChangedMovedDeletedAndExcludesNestedProject() throws Exception {
        var dir = Files.createDirectory(root.resolve("project"));
        var file = dir.resolve("Demo.java");
        var nested = Files.createDirectories(dir.resolve("nested/.git")).getParent();
        Files.writeString(nested.resolve("Other.java"),"class Other { void check(){} }");
        Files.writeString(file,"class Demo {\nvoid check(){}\n}");
        try (var app = new LifeTwinRuntime(root.resolve("db"))) {
            var index = app.javaSymbols();
            var first = index.lookup(dir,"check");
            assertEquals(1,first.size());
            assertEquals(2,first.getFirst().line());
            assertEquals(first,index.lookup(dir,"check"));
            Files.writeString(file,"class Demo {\n// check is no longer a method\nvoid next(){}\n}");
            assertTrue(index.lookup(dir,"check").isEmpty());
            assertEquals(3,index.lookup(dir,"next").getFirst().line());
            var moved = Files.move(file,dir.resolve("New.java"));
            assertEquals("New.java",index.lookup(dir,"next").getFirst().file());
            Files.delete(moved);
            assertTrue(index.lookup(dir,"next").isEmpty());
        }
    }
}
