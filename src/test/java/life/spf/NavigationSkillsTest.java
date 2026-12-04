package life.spf;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class NavigationSkillsTest {
    @TempDir Path root;
    @Test void keepPassingRevisionAndRetestRollback() throws Exception {
        Path project = Files.createDirectory(root.resolve("work"));
        Files.writeString(project.resolve("entry.md"),"first\nsecond");
        try (var twin = new LifeTwinRuntime(root.resolve("db"))) {
            var skills = twin.navigationSkills();
            assertEquals(1,skills.publish(project,"entry",0,new NavigationSkills.Rule("first","entry.md:1")));
            assertThrows(IllegalStateException.class,() -> skills.publish(project,"entry",1,new NavigationSkills.Rule("second","entry.md:1")));
            assertEquals(2,skills.publish(project,"entry",1,new NavigationSkills.Rule("second","entry.md:2")));
            assertEquals(3,skills.rollback(project,"entry",2,1));
            assertEquals("entry.md:1",skills.run(project,"entry").getFirst());
            Files.writeString(project.resolve("entry.md"),"changed");
            assertThrows(IllegalStateException.class,() -> skills.run(project,"entry"));
        }
    }
}
