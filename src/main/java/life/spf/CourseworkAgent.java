package life.spf;

import tools.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** One project-local worker for chat requests, on-demand checks and periodic checks. */
final class CourseworkAgent implements AutoCloseable {
    record Settings(String course, int hours, boolean drafts, String model) {}
    record Status(Settings settings, boolean running, String last, String next, String result) {}
    record History(String last, String result) {}
    interface Source { void read(String course, java.util.function.Consumer<String> line) throws Exception; }
    interface WordExport { void save(Coursework.Entry entry) throws Exception; }
    private final WordExport wordExport;
    private final Coursework store;
    private final Workbench.ChatModel model;
    private final Source source;
    private final AssignmentClassifier classifier = new AssignmentClassifier();
    private final ObjectMapper json = new ObjectMapper();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r,"lifetwin-coursework"); t.setDaemon(true); return t;
    });
    private Settings settings;
    private Instant last;
    private String result;
    private boolean running;
    private volatile Process browser;

    CourseworkAgent(Coursework store, Workbench.ChatModel model, Source source) throws Exception {
        this(store,model,source,null);
    }
    CourseworkAgent(Coursework store, Workbench.ChatModel model, Source source, WordExport wordExport) throws Exception {
        this.wordExport = wordExport;
        this.store = store;
        this.model = model;
        this.source = source == null ? this::readBrowser : source;
        String saved = store.setting("schedule");
        settings = saved == null ? new Settings("全部",0,true,"deepseek-v4-flash") : json.readValue(saved,Settings.class);
        String history = store.setting("history");
        History h = history == null ? new History("","尚未检查") : json.readValue(history,History.class);
        last = h.last().isEmpty() ? null : Instant.parse(h.last());
        result = h.result();
        worker.scheduleWithFixedDelay(this::tick,2,30,TimeUnit.SECONDS);
    }
    /** Python that has Playwright. The hermes python usually lacks it; allow an env override. */
    static String pythonExe() {
        String env = System.getenv("LIFETWIN_COURSEWORK_PYTHON");
        if (env != null && !env.isBlank()) return env;
        for (String c : new String[]{"C:/Python314/python.exe", "C:/Python314/python"})
            if (Files.isRegularFile(Path.of(c))) return c;
        return "python";
    }
    private void readBrowser(String course, java.util.function.Consumer<String> line) throws Exception {
        var builder = new ProcessBuilder(pythonExe(),"-X","utf8","tools/chaoxing-reader/scan.py",course);
        // The browser reader does not need the workbench's model or messaging credentials.
        builder.environment().remove("DEEPSEEK_API_KEY");
        builder.environment().remove("LIFETWIN_QQ_TOKEN");
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        browser = process;
        try (var input = process.inputReader(StandardCharsets.UTF_8)) {
            String record;
            while ((record=input.readLine()) != null) line.accept(record);
            if(process.waitFor()!=0) throw new IOException("学习通读取器退出，请检查登录状态或 Python Playwright");
        } finally { process.destroy(); browser=null; }
    }
    private synchronized void tick() {
        if(settings.hours()>0 && !running && (last==null || !Instant.now().isBefore(last.plus(Duration.ofHours(settings.hours())))))
            start();
    }
    synchronized Status configure(Settings proposed) throws Exception {
        if(proposed.course()==null || proposed.course().isBlank() || proposed.course().length()>120 ||
            proposed.hours()<0 || proposed.hours()>168 || proposed.model()==null ||
            (!Set.of("deepseek-v4-flash","deepseek-v4-pro").contains(proposed.model()) && !model.customModels().containsKey(proposed.model())))
            throw new IllegalArgumentException("请选择课程、模型及 0 至 168 小时的间隔");
        settings = new Settings(proposed.course().trim(),proposed.hours(),proposed.drafts(),proposed.model());
        store.setting("schedule",json.writeValueAsString(settings));
        return status();
    }
    synchronized Status start() {
        if(!running){
            running=true;
            var selected=settings;
            result="正在读取学习通";
            worker.execute(()->scan(selected));
        }
        return status();
    }
    synchronized Status status() {
        String next=settings.hours()==0 ? "" : (last==null ? Instant.now() : last.plus(Duration.ofHours(settings.hours()))).toString();
        return new Status(settings,running,last==null?"":last.toString(),next,result);
    }
    private void scan(Settings selected) {
        var messages = new Stats();
        try {
            source.read(selected.course(), line -> {
                try {
                    var event=json.readTree(line);
                    if(event.has("warning")) messages.warn(event.path("warning").asText());
                    if(event.has("course")) messages.courses++;
                    if(event.has("assignment")) {
                        var assignment=json.treeToValue(event.path("assignment"),Coursework.Assignment.class);
                        var entry=store.sync(assignment);
                        messages.rows++;
                        if (!assignment.done() && entry.draftVersion()==0) {
                            var verdict = classifier.classify(assignment);
                            if (verdict.tier()==AssignmentClassifier.Tier.BLOCKED) {
                                // 不能做：收集信息与原因存档，供用户本人完成，绝不编造
                                store.blockedNote(entry, verdict.reason());
                                messages.blocked++;
                            } else if (selected.drafts()) {
                                // 能做：生成可编辑初稿存草稿（仍不替交）
                                try {
                                    String draft=model.answer(selected.model(),json.writeValueAsString(assignment),
                                        "仅依据给定题目完成可编辑作业初稿。题目引用课本页码或图片但缺少内容时，明确列出缺失材料，不虚构题干或答案。控制在 1800 中文字以内。");
                                    store.generatedDraft(entry,draft);
                                    messages.drafts++;
                                } catch(Exception failure){ messages.warn("初稿未保存，请检查模型或作业版本"); }
                            }
                        }
                        if (selected.drafts() && !assignment.done() && wordExport!=null) {
                            var current=store.entry(entry.id());
                            if(current.draftVersion()>0) {
                                try { wordExport.save(current); }
                                catch(Exception failure){ messages.warn("已保留初稿，Word 导出失败"); }
                            }
                        }
                    }
                } catch(Exception failure){ messages.warn("一条记录处理失败"); }
            });
        } catch(Exception failure){ messages.warn("检查未完成，请核对浏览器登录和读取器"); }
        synchronized(this){
            last=Instant.now();
            result=messages.summary();
            try { store.setting("history",json.writeValueAsString(new History(last.toString(),result))); }
            catch(Exception failure){ result+="；运行记录保存失败"; }
            running=false;
        }
    }
    private static final class Stats {
        int courses,rows,drafts,blocked,warnings;
        String first="";
        void warn(String warning){warnings++;if(first.isBlank()) first=warning;}
        String summary(){return "已检查 "+courses+" 门课，读取 "+rows+" 项作业，能做新增 "+drafts+" 份初稿，不能做 "+blocked+" 项已存档待你本人完成"
            +(warnings==0?"":"；"+warnings+" 项异常："+first);}
    }
    public void close() {
        worker.shutdownNow();
        // 等巡检线程真的收尾再返回。
        //
        // 这一步之后调用方（工作台）紧接着就会关数据库 owner，而一次巡检的末尾正好要往同一个库里
        // 写一条 history。shutdownNow 只发中断、不等结束，于是「库已经关了、巡检还在写」
        // 会让 H2 的 MVStore 直接 panic（关库时抛出「Writing to FileChannel failed」），
        // 表现成一个和巡检毫无关系的测试随机变红。顺序在这里：先让写的人停下，再关库。
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        var p=browser;
        if(p!=null)p.destroy();
    }
}
