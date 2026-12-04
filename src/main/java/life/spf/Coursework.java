package life.spf;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.ObjectMapper;

/** Project-scoped course assignments, identified by course and source assignment ID. */
final class Coursework {
    record Assignment(String courseId, String workId, String course, String title, String due,
                      String instructions, boolean done) {}
    record Entry(String id, int version, Assignment assignment, String draft, int draftVersion) {}
    private final LifeTwinRuntime runtime;
    private final String scope;
    private final ObjectMapper json = new ObjectMapper();

    Coursework(LifeTwinRuntime runtime, Path project) throws Exception {
        this.runtime = runtime;
        scope = runtime.store().projectScope(project.toRealPath().toString());
    }

    String setting(String key) throws Exception {
        synchronized(runtime) {
            return runtime.store().latest(scope,"course-agent/"+key).map(Memory.Fact::body).orElse(null);
        }
    }
    void setting(String key,String value) throws Exception {
        synchronized(runtime) {
            String id="course-agent/"+key;
            var prior=runtime.store().latest(scope,id);
            runtime.store().append(scope,id,prior.map(Memory.Fact::version).orElse(0),value,"coursework-agent","course-config");
        }
    }
    Entry sync(Assignment a) throws Exception {
        synchronized(runtime) {
            String id="coursework/"+a.courseId()+"/"+a.workId();
            var prior=runtime.store().latest(scope,id);
            if(prior.isEmpty())return save(a,0);
            var old=entry(id);
            var merged=new Assignment(a.courseId(),a.workId(),a.course(),a.title(),
                a.due().isBlank()?old.assignment().due():a.due(),
                a.instructions().isBlank()?old.assignment().instructions():a.instructions(),a.done());
            return save(merged,old.version());
        }
    }
    void generatedDraft(Entry observed,String draft) throws Exception {
        synchronized(runtime) {
            var actual=entry(observed.id());
            if(actual.version()!=observed.version() || actual.draftVersion()!=0)
                throw new IllegalStateException("作业或草稿已更新");
            if(draft==null || draft.isBlank() || draft.length()>3900)throw new IllegalArgumentException("无有效初稿");
            runtime.store().append(scope,"draft/"+actual.id(),0,draft,"coursework-agent","course-draft");
        }
    }

    private static void field(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max)
            throw new IllegalArgumentException("请检查课程、标题和作业编号");
    }

    Entry save(Assignment a, int expected) throws Exception {
        if (a.courseId() == null || !a.courseId().matches("[A-Za-z0-9_-]{1,80}") ||
            a.workId() == null || !a.workId().matches("[A-Za-z0-9_-]{1,80}"))
            throw new IllegalArgumentException("请填写有效的课程和作业编号");
        field(a.course(),120); field(a.title(),240);
        if (a.instructions() == null || a.instructions().length() > 2200)
            throw new IllegalArgumentException("作业要求最多 2200 字");
        if (a.due() == null) throw new IllegalArgumentException("缺少截止时间字段");
        if (!a.due().isEmpty()) {
            try { Instant.parse(a.due()); }
            catch (java.time.DateTimeException invalid) { throw new IllegalArgumentException("截止时间无效"); }
        }
        String id = "coursework/" + a.courseId() + "/" + a.workId();
        synchronized (runtime) {
            runtime.store().append(scope,id,expected,json.writeValueAsString(a),"学习通","course-assignment");
            return entry(id);
        }
    }

    Entry entry(String id) throws Exception {
        synchronized (runtime) {
            var fact = runtime.store().latest(scope,id).filter(f -> f.kind().equals("course-assignment"))
                .orElseThrow(() -> new IllegalArgumentException("找不到作业"));
            var draft = runtime.store().latest(scope,"draft/" + id);
            return new Entry(id,fact.version(),json.readValue(fact.body(),Assignment.class),
                draft.map(Memory.Fact::body).orElse(""),draft.map(Memory.Fact::version).orElse(0));
        }
    }

    List<Entry> list() throws Exception {
        synchronized (runtime) {
            var rows = new java.util.ArrayList<Entry>();
            for (var f : runtime.store().current(scope))
                if (f.kind().equals("course-assignment")) rows.add(entry(f.subject()));
            rows.sort(java.util.Comparator.comparing(e -> e.assignment().due().isEmpty() ? Instant.MAX : Instant.parse(e.assignment().due())));
            return rows;
        }
    }

    /** Record why an assignment cannot be auto-drafted, plus the context the user needs to finish it. */
    void blockedNote(Entry entry, String reason) throws Exception {
        synchronized (runtime) {
            String id = "blocked/" + entry.id();
            var prior = runtime.store().latest(scope, id);
            String body = reason + "\n题面：" + entry.assignment().instructions();
            if (body.length() > 3900) body = body.substring(0, 3900);
            if (prior.map(Memory.Fact::body).filter(body::equals).isPresent()) return; // idempotent
            runtime.store().append(scope, id, prior.map(Memory.Fact::version).orElse(0), body, "coursework-agent", "course-blocked");
        }
    }

    boolean hasBlockedNote(Entry entry) throws Exception {
        // 锁的对象是存储 owner（Memory 每个方法自己就在它的监视器里），不再是 synchronized (runtime)。
        return runtime.store().latest(scope, "blocked/" + entry.id()).isPresent();
    }

    Entry saveDraft(String id, String body, int expected) throws Exception {
        entry(id);
        if (body.isBlank() || body.length() > 3900) throw new IllegalArgumentException("草稿长度须为 1 至 3900 字");
        runtime.store().append(scope,"draft/" + id,expected,body,"local user","course-draft");
        return entry(id);
    }
}
