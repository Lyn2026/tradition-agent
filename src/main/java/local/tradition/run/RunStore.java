package local.tradition.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import local.tradition.config.AgentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * run 级事件日志：一个 run 一个 JSONL 文件，只 append、永不修改。
 *
 * <p>为什么放 workspace 而不是 java.io.tmpdir：tmpdir 会被系统清理，续跑要的是"活过重启"。
 * 为什么用前导点：list_dir 少把它数进用户文件。
 *
 * <p>写盘方式刻意选 Files.write(CREATE, APPEND) 每次开关文件：
 * 简单、掉电最多丢一行；如果改成常开 BufferedWriter，进程被 kill 时缓冲区里的几行会全部消失，
 * 而"被 kill"恰恰是这个日志存在的理由。
 */
@Component
public class RunStore {

    private static final Logger log = LoggerFactory.getLogger(RunStore.class);

    private final ObjectMapper mapper;
    private final Path dir;
    /** runId -> 已写入的最大 seq。续跑前必须先 load 一次把这里填上，否则会从 1 重新编号。 */
    private final Map<String, Integer> lastSeq = new ConcurrentHashMap<>();

    // 有两个构造器，Spring 不会再猜：必须显式标出容器用哪个。
    // 不标就会去找无参构造器，然后 "No default constructor found" 直接起不来（实测踩过）。
    @org.springframework.beans.factory.annotation.Autowired
    public RunStore(AgentProperties props, ObjectMapper mapper) {
        this(mapper, Path.of(props.workspaceRoot()));
    }

    /** 包可见构造：单测用它把目录指到临时目录，不必造一个完整的 AgentProperties。 */
    RunStore(ObjectMapper mapper, Path root) {
        this.mapper = mapper;
        this.dir = root.toAbsolutePath().normalize().resolve(".runs");
    }

    /**
     * 新 run：写 RUN_START，返回 seq=1。同 runId 已存在时抛异常，绝不覆盖——
     * 覆盖等于把"上次崩溃的档案"删掉，续跑就彻底没依据了。
     */
    public synchronized int start(String runId, String sessionId, String userInput, long startedEpochMs) {
        if (exists(runId)) {
            throw new IllegalStateException("run 已存在：" + runId);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessionId", sessionId);
        data.put("user", userInput == null ? "" : userInput);
        data.put("startedEpochMs", startedEpochMs);
        return append(runId, RunEvent.RUN_START, data);
    }

    /**
     * 追加一行：seq 来自 lastSeq 自增（首次使用先扫一遍文件取 max(seq)）。
     * 用 LinkedHashMap 的组织方式保证字段顺序稳定，方便肉眼读日志、也方便 diff。
     */
    public synchronized int append(String runId, String type, Map<String, Object> data) {
        try {
            Files.createDirectories(dir);
            int base = lastSeq.computeIfAbsent(runId, this::scanMaxSeq);
            int seq = base + 1;
            lastSeq.put(runId, seq);

            RunEvent ev = new RunEvent(seq, type, System.currentTimeMillis(),
                    data == null ? Map.of() : new LinkedHashMap<>(data));
            String line = mapper.writeValueAsString(ev) + "\n";
            Files.write(file(runId), line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return seq;
        } catch (IOException e) {
            throw new IllegalStateException("事件落盘失败（" + runId + "）：" + e.getMessage(), e);
        }
    }

    /** 读全量（续跑用）。文件不存在返回空 list；解析失败的行跳过（崩溃可能留下半行）。 */
    public List<RunEvent> load(String runId) {
        Path f = file(runId);
        if (!Files.isRegularFile(f)) {
            return List.of();
        }
        List<RunEvent> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    RunEvent ev = mapper.readValue(line, RunEvent.class);
                    if (ev != null) out.add(ev);
                } catch (Exception bad) {
                    // 崩溃时最后一行可能只写了一半：跳过它，不要因此丢掉整个档案
                    log.warn("事件行解析失败（{}），已跳过：{}", runId, bad.getMessage());
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("事件读取失败（" + runId + "）：" + e.getMessage(), e);
        }
        if (!out.isEmpty()) {
            lastSeq.put(runId, out.get(out.size() - 1).seq());
        }
        return out;
    }

    public boolean exists(String runId) {
        return Files.isRegularFile(file(runId));
    }

    public Path file(String runId) {
        return dir.resolve(safe(runId) + ".jsonl");
    }

    /**
     * runId 会被拼进文件名：只留字母数字与 _ -，其余一律替换。
     * 刻意连点也不留：runId 是 UUID，用不到点；而放行点会让 ".." 活下来，
     * "../.." 只要有一个分隔符没被替换就能把日志写出工作区。
     */
    private static String safe(String runId) {
        return runId == null ? "null" : runId.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private int scanMaxSeq(String runId) {
        Path f = file(runId);
        if (!Files.isRegularFile(f)) return 0;
        int max = 0;
        try {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    RunEvent ev = mapper.readValue(line, RunEvent.class);
                    if (ev != null && ev.seq() > max) max = ev.seq();
                } catch (Exception ignored) {
                    // 半行：忽略，取到前面的 seq 就够用了
                }
            }
        } catch (IOException e) {
            log.warn("扫描 seq 失败（{}）：{}", runId, e.getMessage());
        }
        return max;
    }
}
