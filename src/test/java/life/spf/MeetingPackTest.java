package life.spf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Instant;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

class MeetingPackTest {
    @TempDir Path temp;
    @Test void meetingIncludesOnlyOpenDueCommitmentsAndPreventsOverwrite() throws Exception {
        var a = Files.createDirectory(temp.resolve("a")); var b = Files.createDirectory(temp.resolve("b"));
        var start = Instant.parse("2026-12-01T02:00:00Z"); var end = start.plusSeconds(1800);
        var output = temp.resolve("meeting.zip");
        try (var app = new LifeTwinRuntime(temp.resolve("db"))) {
            app.layers().promise(a,"open",0,start,"bring findings");
            app.layers().promise(b,"future",0,end,"later item");
            MeetingPack.prepare(app,a,b,"review",start,end,output);
            assertThrows(FileAlreadyExistsException.class,() -> MeetingPack.prepare(app,a,b,"other",start,end,output));
        }
        try (var zip = new ZipFile(output.toFile())) {
            assertNotNull(zip.getEntry("meeting.ics"));
            try (var doc = new ZipInputStream(zip.getInputStream(zip.getEntry("brief.docx")))) {
                for (ZipEntry e; (e = doc.getNextEntry()) != null;) {
                    if (e.getName().equals("word/document.xml")) {
                        String text = new String(doc.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                        assertTrue(text.contains("bring findings")); assertFalse(text.contains("later item"));
                        return;
                    }
                }
                fail("Word body missing");
            }
        }
    }
}
