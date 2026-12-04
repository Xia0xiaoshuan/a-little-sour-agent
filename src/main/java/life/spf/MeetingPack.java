package life.spf;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.List;
import java.util.zip.*;

/** Prepares project evidence, due commitments and an unsent calendar draft together. */
public final class MeetingPack {
    private MeetingPack() {}
    public static void prepare(LifeTwinRuntime runtime, Path first, Path second, String title,
                               Instant start, Instant end, Path output) throws Exception {
        if (!end.isAfter(start)) throw new IllegalArgumentException("Meeting must end after it starts");
        Path target = output.toAbsolutePath();
        Path staging = Files.createTempDirectory(target.getParent(),".meeting-");
        Path doc = staging.resolve("brief.docx"), calendar = staging.resolve("meeting.ics"), zip = staging.resolve("pack.zip");
        try {
            OfficeDrafts.calendar(calendar,title,start,end);
            var brief = new StringBuilder(title).append("\n\n").append(runtime.compare(first,second));
            for (var project : List.of(first,second)) {
                brief.append("\nDue by meeting: ").append(project.getFileName()).append('\n');
                var items = runtime.layers().due(project,start);
                if (items.isEmpty()) brief.append("(none)\n");
                for (var item : items) brief.append(item.subject()).append(" v").append(item.version())
                    .append(" | ").append(item.content().replace('\n',' ')).append('\n');
            }
            OfficeDrafts.document(doc,brief.toString());
            try (var stream = new ZipOutputStream(Files.newOutputStream(zip))) {
                add(stream,doc);
                add(stream,calendar);
            }
            Files.createLink(target,zip);
        } finally {
            Files.deleteIfExists(zip); Files.deleteIfExists(calendar); Files.deleteIfExists(doc); Files.deleteIfExists(staging);
        }
    }

    private static void add(ZipOutputStream zip,Path file) throws IOException {
        zip.putNextEntry(new ZipEntry(file.getFileName().toString()));
        Files.copy(file,zip);
        zip.closeEntry();
    }
}
