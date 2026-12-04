package life.spf;

import java.nio.file.*;
import java.time.Instant;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class OfficeDraftsTest {
    @TempDir Path dir;
    @Test void parseDraftsAndPreserveExistingFiles() throws Exception {
        var doc = dir.resolve("report.docx");
        OfficeDrafts.document(doc,"Review <A> & B");
        try (var zip = new ZipFile(doc.toFile())) {
            var xml = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(zip.getInputStream(zip.getEntry("word/document.xml")));
            assertEquals("Review <A> & B",xml.getDocumentElement().getTextContent());
        }
        assertThrows(FileAlreadyExistsException.class,() -> OfficeDrafts.document(doc,"replace"));
        var start = Instant.parse("2026-12-01T02:00:00Z");
        var file = dir.resolve("meeting.ics");
        OfficeDrafts.calendar(file,"A,B;" + "abcdef".repeat(25),start,start.plusSeconds(1800));
        String content = Files.readString(file);
        assertTrue(content.contains("DTSTART:20261201T020000Z"));
        assertTrue(content.contains("SUMMARY:A\\,B\\;"));
        assertTrue(content.contains("\r\n "));
        assertThrows(IllegalArgumentException.class,() -> OfficeDrafts.calendar(file,"meeting",start,start));
    }
}
