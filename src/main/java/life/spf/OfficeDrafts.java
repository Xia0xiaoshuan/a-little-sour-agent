package life.spf;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.zip.*;
import javax.xml.stream.XMLOutputFactory;

/** Offline document and calendar adapters. Calling these methods never sends or schedules anything. */
public final class OfficeDrafts {
    private static final String WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private OfficeDrafts() {}

    public static void document(Path output, String text) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            entry(zip,"[Content_Types].xml","<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>");
            entry(zip,"_rels/.rels","<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>");
            var xmlText = new StringWriter();
            var xml = XMLOutputFactory.newFactory().createXMLStreamWriter(xmlText);
            xml.writeStartElement("w","document",WORD);
            xml.writeNamespace("w",WORD);
            xml.writeStartElement("w","body",WORD);
            for (String line : text.lines().toList()) {
                xml.writeStartElement("w","p",WORD);
                xml.writeStartElement("w","r",WORD);
                xml.writeStartElement("w","t",WORD);
                xml.writeCharacters(line);
                xml.writeEndElement(); xml.writeEndElement(); xml.writeEndElement();
            }
            xml.writeEndElement(); xml.writeEndElement(); xml.close();
            entry(zip,"word/document.xml",xmlText.toString());
        }
        Files.write(output,bytes.toByteArray(),StandardOpenOption.CREATE_NEW);
    }

    private static void entry(ZipOutputStream zip,String name,String value) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(value.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    public static void calendar(Path output, String title, Instant start, Instant end) throws IOException {
        if (!end.isAfter(start) || title.isBlank() || title.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Provide a single-line title and an end after start");
        var utc = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
        String escaped = title.replace("\\","\\\\").replace(";","\\;").replace(",","\\,");
        var result = new StringBuilder();
        for (String line : new String[]{"BEGIN:VCALENDAR","VERSION:2.0","PRODID:-//SPF LifeTwin//EN",
                "BEGIN:VEVENT","UID:" + UUID.randomUUID() + "@lifetwin.local","DTSTAMP:" + utc.format(Instant.now()),
                "DTSTART:" + utc.format(start),"DTEND:" + utc.format(end),"SUMMARY:" + escaped,
                "END:VEVENT","END:VCALENDAR"}) {
            int octets = 0;
            for (int i = 0; i < line.length();) {
                int cp = line.codePointAt(i);
                String ch = Character.toString(cp);
                int size = ch.getBytes(StandardCharsets.UTF_8).length;
                if (octets + size > 75) { result.append("\r\n "); octets = 1; }
                result.append(ch);
                octets += size;
                i += Character.charCount(cp);
            }
            result.append("\r\n");
        }
        Files.writeString(output,result.toString(),StandardOpenOption.CREATE_NEW);
    }
}
