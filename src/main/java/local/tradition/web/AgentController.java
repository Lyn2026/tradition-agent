package local.tradition.web;

import jakarta.servlet.http.HttpServletResponse;
import local.tradition.agent.AgentResult;
import local.tradition.agent.AgentRunner;
import local.tradition.config.AgentProperties;
import local.tradition.llm.ChatMessage;
import local.tradition.mcp.McpClientManager;
import local.tradition.memory.ConversationMemory;
import local.tradition.run.CancellationToken;
import local.tradition.run.RunRegistry;
import local.tradition.run.SseSession;
import local.tradition.skill.SkillTools;
import local.tradition.tool.ToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

@RestController
@RequestMapping("/api/agent")
@Slf4j
public class AgentController {

    @Autowired
    RunRegistry runRegistry;
    private final AgentRunner runner;
    private final ToolRegistry registry;
    private final ConversationMemory memory;
    private final AgentProperties props;
    private final McpClientManager mcpManager;
    private final SkillTools skillTools;
    private final ExecutorService agentPool;
    public AgentController(AgentRunner runner, ToolRegistry registry, ConversationMemory memory, AgentProperties props, McpClientManager mcpManager, SkillTools skillTools,ExecutorService agentPool) {
        this.runner = runner;
        this.registry = registry;
        this.memory = memory;
        this.props = props;
        this.mcpManager = mcpManager;
        this.skillTools = skillTools;
        this.agentPool = agentPool;
    }

    private static boolean isPointer(ChatMessage m) {
        return "tool".equals(m.role()) && m.content() != null && m.content().startsWith("[已执行 ");
    }

    /**
     * 和 ConversationMemory.weight 同口径：tool_calls 的 JSON 也算。
     */
    private static int len(ChatMessage m) {
        int n = m.content() == null ? 0 : m.content().length();
        for (ChatMessage.ToolCall c : m.toolCalls()) {
            n += 20 + c.name().length() + c.argumentsJson().length();
        }
        return n;
    }

    private static int sum(List<ChatMessage> list) {
        int n = 0;
        for (ChatMessage m : list) n += len(m);
        return n;
    }

    private static Map<String, Object> row(ChatMessage m) {
        Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("role", m.role());
        r.put("toolName", m.toolName());
        r.put("toolCalls", m.toolCalls().size());
        r.put("chars", len(m));
        r.put("pointer", isPointer(m));
        String c = m.content() == null ? "" : m.content().strip().replace("\r", "").replace("\n", " ⏎ ");
        r.put("head", c.substring(0, Math.min(90, c.length())));
        return r;
    }

    private static List<Map<String, Object>> rows(List<ChatMessage> list) {
        List<Map<String, Object>> out = new java.util.ArrayList<>(list.size());
        for (ChatMessage m : list) out.add(row(m));
        return out;
    }

    /**
     * 同步跑一次 Agent，返回最终回答 + 完整轨迹。
     */
    @PostMapping("/run")
    public AgentResult run(@RequestBody RunRequest req) {
        if (req == null || req.message() == null || req.message().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "message 不能为空");
        }
        String sessionId = (req.sessionId() == null || req.sessionId().isBlank()) ? "default" : req.sessionId();
        String runId = (req.runId() == null || req.runId().isBlank()) ? UUID.randomUUID().toString() : req.runId();
        log.info("run 开始 runId={} session={}", runId, sessionId);
        CancellationToken token;
        try {
            token = runRegistry.register(runId);
        } catch (IllegalStateException dup) {
            // 客户端自带 runId 撞号是调用方的错，用 409 而不是 500：调用方能据此换 id 重试
            throw new ResponseStatusException(HttpStatus.CONFLICT, dup.getMessage());
        }
        try {
            return runner.run(sessionId, req.message(), token);
        } finally {
            runRegistry.remove(runId);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam(required = false) String sessionId,
            @RequestParam String message,
            @RequestParam(required = false) String runId,
            HttpServletResponse resp) {
        if (message == null || message.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "message 不能为空");
        }
        String sid = (sessionId == null || sessionId.isBlank()) ? "default" : sessionId;
        String rid = (runId == null || runId.isBlank()) ? UUID.randomUUID().toString() : runId;

        log.info("run 开始 runId={} session={}", rid, sid);
        CancellationToken token;
        try {
            token = runRegistry.register(rid);
        } catch (IllegalStateException dup) {
            // 客户端自带 runId 撞号是调用方的错，用 409 而不是 500：调用方能据此换 id 重试
            throw new ResponseStatusException(HttpStatus.CONFLICT, dup.getMessage());
        }
        resp.setHeader("X-Accel-Buffering", "no");
        resp.setHeader("Cache-Control", "no-cache");

        SseSession s = new SseSession(rid, token, 30 * 60 * 1000L);
        try{
            agentPool.submit(() -> {
                try {
                    s.send("run", Map.of("runId", rid, "sessionId", sid));
                    AgentResult r = runner.run(sid, message, token, s::send);   // ← 见 ②
                    s.send("result", r);
                } catch (Exception e) {
                    // 业务异常在虚拟线程里，外面的 catch 接不到，只能在这里兜
                    log.error("stream 执行失败 run={}", rid, e);
                    s.send("error", Map.of("message", String.valueOf(e.getMessage())));
                } finally {
                    runRegistry.remove(rid);
                    s.close();

                }
            });
        }catch (RuntimeException e) {
            runRegistry.remove(rid);
            s.close();
            throw e;
        }

        return s.emitter();
    }

    @DeleteMapping("/runs/{runId}")
    public Map<String, Object> cancel(@PathVariable String runId) {
        CancellationToken t = runRegistry.get(runId);
        if (t == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "run 不存在或已结束");
        }
        t.cancel("api-delete");
        // 返回"已置位"而不是"已停止"：真正停下要等循环走到检查点，最多一轮
        return Map.of("runId", runId, "cancelRequested", true);
    }
    /**
     * 清空某个会话的记忆。
     */
    @DeleteMapping("/sessions/{sessionId}")
    public Map<String, Object> reset(@PathVariable String sessionId) {
        memory.reset(sessionId);
        // 记忆清了，技能加载记录必须一起清。否则下次请求 load_skill 会回"本会话已加载过"，
        // 而上文根本没有正文——模型信了这句空话就退回 run_shell 瞎试（实测可复现）。
        skillTools.forget(sessionId);
        return Map.of("sessionId", sessionId, "cleared", true);
    }

    /**
     * 看一眼记忆当前长什么样：锚点、折叠后的摘要、最近原文的逐条轮廓。
     * 排查"模型为什么忘了上一轮干了什么"时，先看这里比看日志快。
     */
    @GetMapping("/sessions/{sessionId}/memory")
    public Map<String, Object> memoryOf(@PathVariable String sessionId) {
        java.util.List<Map<String, Object>> rows = new java.util.ArrayList<>();
        int chars = 0;
        for (local.tradition.llm.ChatMessage m : memory.history(sessionId)) {
            // 口径必须和 ConversationMemory 的预算一致：tool_calls 的 JSON 也占 token，
            // 只统计 content 会让"记忆字符"系统性偏小，排查预算时对不上账。
            int n = len(m);
            chars += n;
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("role", m.role());
            row.put("toolName", m.toolName());
            row.put("toolCalls", m.toolCalls().size());
            row.put("chars", n);
            row.put("head", m.content() == null ? "" : m.content().strip().substring(0, Math.min(80, m.content().strip().length())));
            rows.add(row);
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("sessionId", sessionId);
        out.put("messages", rows.size());
        out.put("historyChars", chars);
        out.put("summary", memory.summaryText(sessionId));
        out.put("history", rows);
        return out;
    }

    /**
     * 四层视图：把记忆拆成"锚点 / 结构化摘要 / 最近原文 / 指针"分别列出来，
     * 同时给出本轮真正发给模型的 messages 快照。
     *
     * <p>为什么分层要在服务端算：锚点和最近原文在内存里本来就是两个 List，
     * 让客户端靠"是不是第 1 条"去推断，以后加层就会错位。
     *
     * <p>为什么要和 context 一起看：记忆只说明"存了什么"，看不到"送了什么"。
     * 两个数对不上时，差额通常来自 system + 技能正文 + 本轮尚未回收的工具结果。
     */
    @GetMapping("/sessions/{sessionId}/debug")
    public Map<String, Object> debug(@PathVariable String sessionId) {
        List<ChatMessage> anchors = memory.anchors(sessionId);
        List<ChatMessage> recent = memory.recent(sessionId);
        String summary = memory.summaryText(sessionId);

        List<Map<String, Object>> pointers = new java.util.ArrayList<>();
        for (ChatMessage m : recent) {
            if (isPointer(m)) pointers.add(row(m));
        }

        Map<String, Object> mem = new java.util.LinkedHashMap<>();
        mem.put("anchorCount", anchors.size());
        mem.put("anchorChars", sum(anchors));
        mem.put("anchor", rows(anchors));
        mem.put("summaryChars", summary.length());
        mem.put("summary", summary);
        mem.put("recentCount", recent.size());
        mem.put("recentChars", sum(recent));
        mem.put("budgetChars", props.memoryRecentMaxChars());
        mem.put("recent", rows(recent));
        mem.put("pointerCount", pointers.size());
        mem.put("pointers", pointers);

        List<ChatMessage> ctx = runner.lastContext(sessionId);
        Map<String, Object> c = new java.util.LinkedHashMap<>();
        c.put("messages", ctx.size());
        c.put("chars", sum(ctx));
        c.put("peakPromptTokens", runner.peakPromptTokens(sessionId));
        c.put("rows", rows(ctx));

        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("sessionId", sessionId);
        out.put("memory", mem);
        out.put("context", c);
        return out;
    }

    /**
     * 当前暴露给模型的工具与 schema，方便排查"模型为什么不调工具"。
     */
    @GetMapping("/tools")
    public List<Map<String, Object>> tools() {
        return registry.specs().stream().map(t -> Map.of("name", t.name(), "description", t.description(), "parameters", t.parameters())).toList();
    }

    /**
     * 重连所有 MCP server（server 重启后 session 失效，用它恢复，不必重启 agent）。
     */
    @PostMapping("/mcp/reload")
    public Map<String, Object> reloadMcp() {
        mcpManager.reload();
        return Map.of("reloaded", true, "mcp", mcpManager.status());
    }

    @GetMapping("/info")
    public Map<String, Object> info() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("model", props.model());
        m.put("baseUrl", props.baseUrl());
        m.put("numCtx", props.numCtx());
        m.put("maxSteps", props.maxSteps());
        m.put("timeBudgetMs", props.timeBudget().toMillis());
        m.put("tokenBudget", props.tokenBudget());
        m.put("skillRouting", props.skillRouting());
        m.put("workspaceRoot", props.workspaceRoot());
        m.put("tools", registry.specs().stream().map(t -> t.name()).toList());
        m.put("mcp", mcpManager.status());
        return m;
    }

    public record RunRequest(String sessionId, String message, String runId) {
    }
}
