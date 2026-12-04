package life.spf;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

/**
 * Embedded single-user runtime: 一个数据目录的一个运行实例。
 *
 * <p>它**不再拥有连接**——连接和锁归 {@link Store}（唯一 owner）。这个类只是把 owner 之上的
 * 各个门面（记忆、层、导航、符号索引、项目对照）装配到一起。谁才是 owner 这件事很重要：
 * 工作台、对话、定时任务原来各 new 一个 runtime，于是同一个库上并存了三个 Memory、
 * 三条连接、零互斥；现在它们共用同一个 {@code Store}（见 {@link #database()}）。
 */
public final class LifeTwinRuntime implements AutoCloseable {
    @FunctionalInterface
    public interface Model {
        String answer(String evidence, String question) throws Exception;
    }

    private final life.spf.ext.Store database;
    private final Memory store;
    private final boolean ownsStore;

    /** 打开（必要时创建并升级）一个数据目录：owner 归这个实例，{@link #close()} 会关掉它。 */
    public LifeTwinRuntime(Path dataDirectory) throws Exception {
        this(Store.open(dataDirectory), true);
    }

    /** 复用已有的 owner：调用方负责它的生命周期。 */
    LifeTwinRuntime(life.spf.ext.Store store) {
        this(store, false);
    }

    private LifeTwinRuntime(life.spf.ext.Store database, boolean ownsStore) {
        this.database = database;
        this.store = new Memory(database);
        this.ownsStore = ownsStore;
    }

    /** 存储 owner：任何需要数据库的组件都从这里拿，而不是各开一条连接、各拿一把锁。 */
    life.spf.ext.Store database() { return database; }

    /** 记忆视图（历史名字，保持既有调用不变）。 */
    Memory store() { return store; }

    public JavaSymbols javaSymbols() { return new JavaSymbols(database); }

    public MemoryLayers layers() { return new MemoryLayers(store); }

    public NavigationSkills navigationSkills() { return new NavigationSkills(store); }

    public String identity() throws SQLException { return store.identity(); }

    private String scope(Path project) throws Exception {
        return store.projectScope(project.toRealPath().toString());
    }

    public String ask(Path project, String session, String question, Model model) throws Exception {
        return ConversationService.ask(store,scope(project),session,question,model);
    }

    public String recall(Path project) throws Exception {
        return ConversationService.recall(store,scope(project));
    }

    public void capture(Path project, String subject, int line) throws Exception {
        ProjectEvidence.capture(store,project,subject,line);
    }

    public int correct(Path project, String subject, int expectedVersion, String value) throws Exception {
        return store.append(scope(project),subject,expectedVersion,value,"local user","user-confirmed");
    }

    public String verify(Path project, String subject) throws Exception {
        return ProjectEvidence.verify(store,project,subject);
    }

    public List<String> locate(Path project, String term) throws Exception {
        return SourceLookup.find(project,term);
    }

    public String coordinate(Path first, Path second, Model model) throws Exception {
        return ProjectReview.coordinated(store,first,second,model);
    }

    public String compare(Path first, Path second) throws Exception {
        return ProjectReview.compare(store,first,second);
    }

    public void close() throws SQLException {
        // 共享 owner 归它的创建者关；自己开的才关（重复关闭是安全的）。
        if (ownsStore) database.close();
    }
}
