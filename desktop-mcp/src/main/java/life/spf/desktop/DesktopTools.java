package life.spf.desktop;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import life.spf.OfficeDrafts;
import java.nio.file.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class DesktopTools {
    private final Path root;
    private static final Pattern NAME = Pattern.compile("[\\p{L}0-9_-][\\p{L}0-9 _-]{0,79}");
    private static final Set<String> TYPES = Set.of("txt","docx","xlsx","pptx","ics");
    DesktopTools(Path root) throws Exception { this.root = Files.createDirectories(root).toRealPath(); }

    private static boolean validName(String name) {
        return NAME.matcher(name).matches() && !name.endsWith(" ") &&
            !name.matches("(?i)CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]");
    }

    private Path file(String name,String extension) {
        if (!validName(name) || !TYPES.contains(extension))
            throw new IllegalArgumentException("Use a simple document name");
        return root.resolve(name + "." + extension);
    }

    @Tool(description="List the first 200 regular document names in the configured desktop workspace")
    public List<String> listDocuments() throws Exception {
        try (var stream = Files.list(root)) {
            return stream.filter(p -> Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)).map(p -> p.getFileName().toString())
                .filter(s -> {
                    int dot = s.lastIndexOf('.');
                    return dot > 0 && TYPES.contains(s.substring(dot + 1)) && validName(s.substring(0,dot));
                }).sorted().limit(200).toList();
        }
    }

    @Tool(description="Create a UTF-8 text note in the configured workspace. Existing files are preserved.")
    public String writeNote(@ToolParam(description="Name without extension") String name,String text) throws Exception {
        checkText(text);
        Path target = file(name,"txt");
        Files.writeString(target,text,StandardOpenOption.CREATE_NEW);
        return target.getFileName().toString();
    }

    @Tool(description="Read a UTF-8 text note from the configured workspace")
    public String readNote(String name) throws Exception {
        Path target = file(name,"txt");
        if (!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS) || Files.size(target)>65536)
            throw new IllegalArgumentException("Expected a text note under 64 KiB");
        try (var input = Files.newInputStream(target,LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(65537);
            if (bytes.length > 65536) throw new IllegalArgumentException("Note too large");
            return new String(bytes,java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Tool(description="Read text locally from docx, xlsx or pptx. Section is 1 for a Word body or the one-based sheet/slide number. Returns up to 12000 characters and nextOffset for continuing the same section.")
    public OfficeReader.Preview readOfficeDocument(String name,String format,int section,
            @ToolParam(required=false,description="Use nextOffset from the preceding result; initially omit") Integer offset) throws Exception {
        return OfficeReader.read(file(name,format),format,section,offset == null ? 0 : offset);
    }

    @Tool(description="Create an editable Word .docx with a heading and body paragraphs, or append a section from an existing Word document into a new copy. Names omit the extension.")
    public String writeWordSection(String name, String heading, String text,
            @ToolParam(required=false,description="Optional existing Word document name without extension") String source) throws Exception {
        checkText(heading);
        checkText(text);
        if (heading.length()>350) throw new IllegalArgumentException("Heading too long");
        Path target = file(name,"docx");
        if (Files.exists(target,LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(name);
        Path temp = Files.createTempFile(root,".word-", ".tmp");
        try {
            byte[] prior = null;
            if (source != null && !source.isBlank()) {
                Path original = file(source,"docx");
                if (!Files.isRegularFile(original,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Expected a Word document");
                try (var input = Files.newInputStream(original,LinkOption.NOFOLLOW_LINKS)) {
                    prior = input.readNBytes(8*1024*1024+1);
                }
                if (prior.length>8*1024*1024) throw new IllegalArgumentException("Document exceeds 8 MiB");
            }
            try (var doc = prior == null ? new org.apache.poi.xwpf.usermodel.XWPFDocument()
                    : new org.apache.poi.xwpf.usermodel.XWPFDocument(new java.io.ByteArrayInputStream(prior))) {
                var title = doc.createParagraph();
                title.setSpacingAfter(200);
                var run = title.createRun();
                run.setBold(true);
                run.setFontSize(16);
                run.setText(heading);
                for (String line : text.split("\\R",-1)) {
                    var paragraph = doc.createParagraph();
                    paragraph.setSpacingAfter(80);
                    paragraph.createRun().setText(line);
                }
                try (var output=Files.newOutputStream(temp)) { doc.write(output); }
            }
            Files.createLink(target,temp);
            return target.getFileName().toString();
        } finally { Files.deleteIfExists(temp); }
    }

    @Tool(description="Write a local calendar draft with offset-aware times, without sending invitations")
    public String calendarDraft(String name,String title,String start,String end) throws Exception {
        checkText(title);
        Path target = file(name,"ics");
        OfficeDrafts.calendar(target,title,OffsetDateTime.parse(start).toInstant(),OffsetDateTime.parse(end).toInstant());
        return target.getFileName().toString();
    }

    @Tool(description="List visible Microsoft Word, Excel and PowerPoint windows on the local desktop, with process IDs")
    public String officeWindows() throws Exception {
        return NativeOffice.invoke("/windows.ps1",Map.of("TWIN_WINDOW_ACTION","list"));
    }

    @Tool(description="Minimize, restore or focus an existing Microsoft Office window returned by officeWindows")
    public String manageOfficeWindow(int processId,String action) throws Exception {
        if (processId<1 || !Set.of("minimize","restore","focus").contains(action)) throw new IllegalArgumentException("Invalid window operation");
        return NativeOffice.invoke("/windows.ps1",Map.of("TWIN_WINDOW_ACTION",action,"TWIN_WINDOW_PID",Integer.toString(processId)));
    }

    private static void checkText(String text) {
        if (text.isBlank() || text.length()>12000 || text.contains("\u0000")) throw new IllegalArgumentException("Text must be 1..12000 characters");
    }

    @Tool(description="Use installed Windows Word, Excel or PowerPoint to create a document from text and reopen it for verification. Format is docx, xlsx or pptx.")
    public String createOfficeDocument(String name,String format,String text) throws Exception {
        if (!Set.of("docx","xlsx","pptx").contains(format)) throw new IllegalArgumentException("Unsupported Office format");
        checkText(text);
        Path target = file(name,format);
        if (Files.exists(target,LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(name);
        Path temp = Files.createTempDirectory(root,".office-");
        Path out = temp.resolve("draft."+format);
        try {
            NativeOffice.invoke("/office.ps1",Map.of("TWIN_DOCUMENT_TEXT",text,"TWIN_DOCUMENT_PATH",out.toString(),"TWIN_DOCUMENT_FORMAT",format));
            if (!Files.isRegularFile(out) || Files.size(out)==0) throw new IllegalStateException("Missing Office artifact");
            Files.createLink(target,out);
            return target.getFileName().toString();
        } finally { Files.deleteIfExists(out); Files.deleteIfExists(temp); }
    }
}
