package life.spf;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import javax.tools.*;
import java.net.URI;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;

/**
 * Incremental Java syntax index. No compilation, annotation processing or project code execution.
 *
 * <p>连接来自存储 owner（{@link Store}）：原来这里每次查询都 {@code DriverManager.getConnection}
 * 新开一条连接，是「一个数据目录十几个 owner」里最没道理的一处（它只用一张索引表）。
 * 建表已经在 {@link Store} 的迁移里，这里只做增量更新与查询。
 */
public final class JavaSymbols {
    public record Hit(String file,String name,String kind,long line,String sha256) {}
    private final life.spf.ext.Store store;
    JavaSymbols(life.spf.ext.Store store) { this.store = store; }

    public List<Hit> lookup(Path project, String name) throws Exception {
        if (name.isBlank()) throw new IllegalArgumentException("Expected a Java declaration name");
        Path root = project.toRealPath();
        var result = new ArrayList<Hit>();
        // 索引更新与查询在同一个事务里：半个索引会让「找不到」变成随机答案。
        store.transaction(() -> {
            var db = store.connection();
            var remaining = new HashMap<String,String>();
            try (var all = db.prepareStatement("SELECT file,digest FROM java_file WHERE scope=?")) {
                all.setString(1,root.toString());
                try (var rows = all.executeQuery()) { while (rows.next()) remaining.put(rows.getString(1),rows.getString(2)); }
            }
            var files = new ArrayList<Path>();
            ProjectFiles.walk(root,Set.of("java"),path -> { files.add(path); return FileVisitResult.CONTINUE; });
            for (Path path : files) {
                String file = root.relativize(path).toString().replace('\\','/');
                byte[] bytes = Files.readAllBytes(path);
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                if (digest.equals(remaining.remove(file))) continue;
                remove(db,root,file);
                try (var insert = db.prepareStatement("INSERT INTO java_file VALUES(?,?,?)")) {
                    insert.setString(1,root.toString()); insert.setString(2,file); insert.setString(3,digest); insert.executeUpdate();
                }
                try (var insert = db.prepareStatement("INSERT INTO java_symbol VALUES(?,?,?,?,?)")) {
                    for (Hit hit : parse(file,bytes,digest)) {
                        insert.setString(1,root.toString()); insert.setString(2,file); insert.setString(3,hit.name());
                        insert.setString(4,hit.kind()); insert.setLong(5,hit.line()); insert.addBatch();
                    }
                    insert.executeBatch();
                }
            }
            for (String stale : remaining.keySet()) remove(db,root,stale);
            try (var query = db.prepareStatement("SELECT s.file,s.name,s.kind,s.line_no,f.digest FROM java_symbol s JOIN java_file f USING(scope,file) WHERE s.scope=? AND s.name=? ORDER BY s.file,s.line_no LIMIT 100")) {
                query.setString(1,root.toString()); query.setString(2,name);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) result.add(new Hit(rows.getString(1),rows.getString(2),rows.getString(3),rows.getLong(4),rows.getString(5)));
                }
            }
        });
        return result;
    }

    private static void remove(Connection db,Path root,String file) throws SQLException {
        try (var delete = db.prepareStatement("DELETE FROM java_file WHERE scope=? AND file=?")) {
            delete.setString(1,root.toString()); delete.setString(2,file); delete.executeUpdate();
        }
    }

    private static List<Hit> parse(String file,byte[] bytes,String digest) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("A full JDK is required");
        var src = new SimpleJavaFileObject(URI.create("string:///Source.java"),JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignore) { return new String(bytes,StandardCharsets.UTF_8); }
        };
        var hits = new ArrayList<Hit>();
        try (var manager = compiler.getStandardFileManager(null,null,StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, manager, diagnostic -> {}, List.of("-proc:none"),null,List.of(src));
            for (var unit : task.parse()) {
                var positions = Trees.instance(task).getSourcePositions();
                new TreeScanner<Void,Void>() {
                    void add(Tree node,String name) {
                        long offset = positions.getStartPosition(unit,node);
                        if (offset >= 0 && !name.isEmpty()) hits.add(new Hit(file,name,node.getKind().name(),unit.getLineMap().getLineNumber(offset),digest));
                    }
                    @Override public Void visitClass(ClassTree tree,Void ignored) {
                        add(tree,tree.getSimpleName().toString()); return super.visitClass(tree,ignored);
                    }
                    @Override public Void visitMethod(MethodTree tree,Void ignored) {
                        add(tree,tree.getName().toString()); return super.visitMethod(tree,ignored);
                    }
                }.scan(unit,null);
            }
        }
        return hits;
    }
}
