package life.spf;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Pattern;

/** Local, read-only lookup. Only returns matching source locations. */
public final class SourceLookup {
    private static final Set<String> EXTENSIONS = Set.of("java","py","ts","tsx","js","vue","md","html");

    private SourceLookup() { }

    public static List<String> find(Path directory, String term) throws IOException {
        if (term.isBlank() || term.length() > 120) throw new IllegalArgumentException("Expected a search term of 1-120 characters");
        Path root = directory.toRealPath();
        var results = new ArrayList<String>();
        var query = Pattern.compile(Pattern.quote(term), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        ProjectFiles.walk(root, EXTENSIONS, path -> {
                try (var reader = Files.newBufferedReader(path)) {
                    String line;
                    int n = 0;
                    while ((line = reader.readLine()) != null) {
                        n++;
                        if (query.matcher(line).find()) results.add(root.relativize(path) + ":" + n);
                        if (results.size() == 100) return FileVisitResult.TERMINATE;
                    }
                } catch (java.nio.charset.MalformedInputException ignored) {
                    // Skip legacy encodings; no partial text is submitted to a model.
                }
                return FileVisitResult.CONTINUE;
        });
        return results;
    }
}
