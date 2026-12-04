package life.spf.desktop;

import org.apache.poi.xslf.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.xwpf.usermodel.*;

import java.io.*;
import java.nio.file.*;
import java.util.Locale;
import java.util.zip.ZipInputStream;

public final class OfficeReader {
    private static final int LIMIT = 12000;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    public record Preview(String sectionName, int sectionCount, String text, boolean truncated,Integer nextOffset) {}
    private final StringBuilder text = new StringBuilder();
    private boolean truncated;
    private final int offset;
    private int skip;

    private OfficeReader(int offset) {
        if (offset < 0) throw new IllegalArgumentException("Offset must be non-negative");
        this.offset = offset;
        this.skip = offset;
    }

    static Preview read(Path path, String format, int section, int offset) throws IOException {
        if (section < 1 || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("Expected a regular Office file and a positive section number");
        byte[] bytes;
        try (var input = Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) throw new IOException("Office file exceeds 8 MiB");
        checkArchive(bytes);
        var reader = new OfficeReader(offset);
        var in = new ByteArrayInputStream(bytes);
        return switch (format) {
            case "docx" -> reader.word(in,section);
            case "xlsx" -> reader.excel(in,section);
            case "pptx" -> reader.slides(in,section);
            default -> throw new IllegalArgumentException("Expected docx, xlsx or pptx");
        };
    }

    private static void checkArchive(byte[] bytes) throws IOException {
        int entries = 0;
        long expanded = 0;
        byte[] buffer = new byte[8192];
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            while (zip.getNextEntry() != null) {
                if (++entries > 2048) throw new IOException("Too many Office package entries");
                int count;
                while ((count = zip.read(buffer)) != -1) {
                    expanded += count;
                    if (expanded > 32L * 1024 * 1024) throw new IOException("Expanded Office package too large");
                }
            }
        }
        if (entries == 0) throw new IOException("Invalid Office package");
    }

    private void append(String value) {
        if (truncated) return;
        if (skip >= value.length()) {
            skip -= value.length();
            return;
        }
        if (skip > 0) {
            if (Character.isLowSurrogate(value.charAt(skip))) throw new IllegalArgumentException("Offset splits a Unicode character");
            value = value.substring(skip);
            skip = 0;
        }
        int remaining = LIMIT - text.length();
        if (value.length() > remaining) {
            if (remaining > 0 && Character.isHighSurrogate(value.charAt(remaining-1))) remaining--;
            text.append(value,0,remaining);
            truncated = true;
        } else text.append(value);
    }

    private Preview preview(String label,int count) {
        if (skip != 0) throw new IllegalArgumentException("Offset exceeds section length");
        return new Preview(label,count,text.toString(),truncated,truncated ? offset + text.length() : null);
    }

    private Preview word(InputStream in,int section) throws IOException {
        if (section != 1) throw new IllegalArgumentException("Word body is section 1");
        try (var document = new XWPFDocument(in)) {
            for (var element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) append(paragraph.getText() + "\n");
                if (element instanceof XWPFTable table) {
                    for (var row : table.getRows()) {
                        for (var cell : row.getTableCells()) append(cell.getText() + "\t");
                        append("\n");
                        if (truncated) break;
                    }
                }
                if (truncated) break;
            }
            return preview("body",1);
        }
    }

    private Preview excel(InputStream in,int section) throws IOException {
        try (var workbook = new XSSFWorkbook(in)) {
            var sheet = workbook.getSheetAt(section-1);
            var formatter = new DataFormatter(Locale.ROOT);
            formatter.setUseCachedValuesForFormulaCells(true);
            for (var row : sheet) {
                for (var cell : row) {
                    append(cell.getAddress().formatAsString() + "\t" + formatter.formatCellValue(cell) + "\n");
                    if (truncated) break;
                }
                if (truncated) break;
            }
            return preview(sheet.getSheetName(),workbook.getNumberOfSheets());
        }
    }

    private Preview slides(InputStream in,int section) throws IOException {
        try (var presentation = new XMLSlideShow(in)) {
            var slides = presentation.getSlides();
            for (var shape : slides.get(section-1).getShapes()) {
                if (shape instanceof XSLFTextShape run) append(run.getText() + "\n");
                if (truncated) break;
            }
            return preview("slide " + section,slides.size());
        }
    }
}
