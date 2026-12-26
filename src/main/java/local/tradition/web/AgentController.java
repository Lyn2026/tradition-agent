package local.tradition.web;

import jakarta.servlet.http.HttpServletResponse;
import local.tradition.DTO.ApproveRequest;
import local.tradition.agent.AgentResult;
import local.tradition.agent.AgentRunner;
import local.tradition.config.AgentProperties;
import local.tradition.llm.ChatMessage;
import local.tradition.mcp.McpClientManager;
import local.tradition.memory.ConversationMemory;
import local.tradition.run.*;
import local.tradition.skill.SkillTools;
import local.tradition.tool.ToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.function.BiConsumer;

@RestController
@RequestMapping("/api/agent")
@Slf4j
public class AgentController {

    private final AgentRunner runner;
    private final ToolRegistry registry;
    private final ConversationMemory memory;
    private final AgentProperties props;
    private final McpClientManager mcpManager;
    private final SkillTools skillTools;
    private final ExecutorService agentPool;
    private final RunStore runStore;
    @Autowired
    RunRegistry runRegistry;

    public AgentController(AgentRunner runner, ToolRegistry registry, ConversationMemory memory, AgentProperties props, McpClientManager mcpManager, SkillTools skillTools, ExecutorService agentPool, RunStore runStore) {
        this.runner = runner;
        this.registry = registry;
        this.memory = memory;
        this.props = props;
        this.mcpManager = mcpManager;
        this.skillTools = skillTools;
        this.agentPool = agentPool;
        this.runStore = runStore;
    }

    private static Map<String, Object> map() {
        return new LinkedHashMap<>();
    }

    /**
     * 真正跑一次 run 的唯一路径：注册令牌 → 调 runner → 无论如何都收令牌。
     *
     * <p>令牌不收就是"DELETE 子一个已经结束的 run 会成功"，收早了就是"run 还在跑但取消 404"。
     * 以前 run / stream / resume 各写一遍 try-finally，漏一处就有了两种语义。
     */
    private AgentResult runWith(CancellationToken token, String runId, String sessionId, String message,
                                BiConsumer<String, Object> sink) {
        log.info("run 开始 runId={} session={}", runId, sessionId);
        try {
            return runner.run(runId, sessionId, message, token, sink);
        } finally {
            runRegistry.remove(runId);
        }
    }

    private static boolean isPointer(ChatMessage m) {
        return "tool".equals(m.role()) && m.content() != null && m.content().startsWith("[已执行 ");
    }

    /**
     * 注册 runId 拿取消令牌。
     *
     * <p>以前这段 try/catch 在 /run、/stream、/resume 三处各抄了一遍，改一处忘两处就会出现
     * "一个入口撞号 409、另一个入口 500"。语义只有一句：撞号是调用方的错，回 409 让它换 id。
     */
    private CancellationToken register(String runId) {
        try {
            return runRegistry.register(runId);
        } catch (IllegalStateException dup) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, dup.getMessage());
        }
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
        for (ChatMessage m : list)
            n += len(m);
        return n;
    }

    private static Map<String, Object> row(ChatMessage m) {
        Map<String, Object> r = map();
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
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (ChatMessage m : list)
            out.add(row(m));
        return out;
    }

    @GetMapping("/runs/{runId}")
    public Map<String, Object> state(@PathVariable String runId) {
        var events = runStore.load(runId);
        if (events.isEmpty())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "run 不存在");

        ReplayState st = RunReplay.replay(events);
        ApprovalRecord ap = st.awaitingApproval();
        // 判定顺序有讲究：已结束 > 待批 > 本进程在跑 > 其他（已批未执行/进程崩了）
        String status = st.ended()
                ? ("ANSWER".equals(st.finishReason()) ? "DONE" : "STOPPED")
                : ap != null ? "PENDING_APPROVAL"
                : runRegistry.get(runId) != null ? "RUNNING"
                : "SUSPENDED";
        // F3：没有待批时不再塞一个 "approval":{}。空对象在前端看来和"有待批但字段缺失"没区别，
        // 于是 SUSPENDED（已批未执行）会被误当成"还在等审批"。改成显式的 hasPendingApproval + 缺键。
        Map<String, Object> body = map();
        body.put("runId", runId);
        body.put("status", status);
        body.put("finishReason", st.finishReason() == null ? "" : st.finishReason());
        body.put("turns", st.lastTurn());
        body.put("hasPendingApproval", ap != null);
        if (ap != null) {
            body.put("approval", Map.of("approvalId", ap.approvalId(), "tool", ap.tool(), "arguments", ap.arguments(),
                    "sideEffect", ap.sideEffect().name(), "turn", ap.turn(), "callIndex", ap.callIndex()));
        }
        return body;
    }

    @PostMapping("/runs/{runId}/approve")
    public AgentResult approve(@PathVariable String runId, @RequestBody ApproveRequest req) {

        String decision = req.decision();
        if (!StringUtils.equals(decision, ApprovalRecord.APPROVED) && !StringUtils.equals(decision, ApprovalRecord.REJECTED)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status is not correct");
        }

        List<RunEvent> events = runStore.load(runId);
        // F3：run 根本不存在要回 404，不能落到下面的 409。以前 load 返回空 → replay 出
        // awaitingApproval()==null → 报"没有待审批的操作"，调用方会以为"这个 run 存在但暂时不能批"，
        // 与 state()（L100 有判空）的语义也不一致。
        if (events.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "run 不存在");
        }
        ReplayState replay = RunReplay.replay(events);
        ApprovalRecord awaitingApproval = replay.awaitingApproval();
        if (awaitingApproval == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "当前没有待审批的操作（可能已决定过，或该 run 尚未暂停）：" + runId);
        }
        runStore.append(runId, RunEvent.APPROVAL_RESULT, Map.of("approvalId", awaitingApproval.approvalId(), "decision", decision, "by", req.by() == null ? "anonymous" : req.by(), "note", req.note() == null ? "" : req.note()));
        return resume(runId);
    }

    /**
     * 同步跑一次 Agent，返回最终回答 + 完整轨迹。
     */
    @PostMapping("/run")
    public AgentResult run(@RequestBody RunRequest req) {
        if (req == null || req.message() == null || req.message().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "message 不能为空");
        }
        String sessionId = blankTo(req.sessionId(), "default");
        String runId = blankTo(req.runId(), UUID.randomUUID().toString());
        // 必须由调用方定 runId（缺省才随机）：走自动生成的 id 会让日志文件名、registry 的 key、
        // DELETE 用的 runId 变成三套不同的值，取消永远 404、resume 也找不到文件（实测踩过）。
        return runWith(register(runId), runId, sessionId, req.message(), (k, v) -> {
        });
    }

    /** null / 空串 → 默认值。两个入口（run / stream）都要，别各写一遍三元。 */
    private static String blankTo(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam(required = false) String sessionId, @RequestParam String message,
                             @RequestParam(required = false) String runId, HttpServletResponse resp) {
        if (message == null || message.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "message 不能为空");
        }
        String sid = blankTo(sessionId, "default");
        // 必须用 rid 而不是 adhoc id（见 run() 的注释）：否则 DELETE 能取消、日志写在别的 id 上，
        // GET /runs/{rid} 永远 404、也永远续不上。
        String rid = blankTo(runId, UUID.randomUUID().toString());

        // 令牌在请求线程注册：放进虚拟线程里的话，撞号会变成"HTTP 200 + 一条 error 帧"，而不是 409
        CancellationToken token = register(rid);
        resp.setHeader("X-Accel-Buffering", "no");
        resp.setHeader("Cache-Control", "no-cache");

        SseSession s = new SseSession(rid, token, 30 * 60 * 1000L);
        try {
            agentPool.submit(() -> {
                try {
                    s.send("run", Map.of("runId", rid, "sessionId", sid));
                    s.send("result", runWith(token, rid, sid, message, s::send));
                } catch (Exception e) {
                    // 业务异常在虚拟线程里，外面的 catch 接不到，只能在这里兜
                    log.error("stream 执行失败 run={}", rid, e);
                    s.send("error", Map.of("message", String.valueOf(e.getMessage())));
                } finally {
                    s.close();
                }
            });
        } catch (RuntimeException e) {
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
     * 断点续跑：用事件日志把上次崩溃的 run 接着跑完。
     *
     * <p>先做同步返回而不是 SSE：Step2 的验收判据是"日志与结果"，混进流式接线会让
     * "续跑错"和"流式错"分不清。等这一步绿了，再给 /stream 加一个 resume 参数。
     *
     * <p>续跑也要注册 token：它同样是一次正在执行的 run，必须能被 DELETE /runs/{runId} 取消。
     */
    @PostMapping("/runs/{runId}/resume")
    public AgentResult resume(@PathVariable String runId) {
        ReplayState st = RunReplay.replay(runStore.load(runId));
        if (st.awaitingApproval() != null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该 run 正在等待审批，请先 POST /runs/" + runId + "/approve");
        CancellationToken token = register(runId);
        try {
            return runner.resume(runId, token, (k, v) -> {
            });
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        } finally {
            runRegistry.remove(runId);
        }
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
     *
     * <p>逐条轮廓复用 {@link #row}：这里原来手搓了一份只有 6 个字段、头部 80 字符的版本，
     * 和 /debug 的 90 字符版本对不上，同一段记忆在两页显示的长度不一样。
     */
    @GetMapping("/sessions/{sessionId}/memory")
    public Map<String, Object> memoryOf(@PathVariable String sessionId) {
        List<ChatMessage> history = memory.history(sessionId);
        Map<String, Object> out = map();
        out.put("sessionId", sessionId);
        out.put("messages", history.size());
        // 口径必须和 ConversationMemory 的预算一致：tool_calls 的 JSON 也占 token，
        // 只统计 content 会让"记忆字符"系统性偏小，排查预算时对不上账。
        out.put("historyChars", sum(history));
        out.put("summary", memory.summaryText(sessionId));
        out.put("history", rows(history));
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

        Map<String, Object> mem = map();
        mem.put("anchorCount", anchors.size());
        mem.put("anchorChars", sum(anchors));
        mem.put("anchor", rows(anchors));
        mem.put("summaryChars", summary.length());
        mem.put("summary", summary);
        mem.put("recentCount", recent.size());
        mem.put("recentChars", sum(recent));
        mem.put("budgetChars", props.memoryRecentMaxChars());
        mem.put("recent", rows(recent));
        mem.put("pointerCount", recent.stream().filter(AgentController::isPointer).count());
        mem.put("pointers", rows(recent.stream().filter(AgentController::isPointer).toList()));

        List<ChatMessage> ctx = runner.lastContext(sessionId);
        Map<String, Object> c = map();
        c.put("messages", ctx.size());
        c.put("chars", sum(ctx));
        c.put("peakPromptTokens", runner.peakPromptTokens(sessionId));
        c.put("rows", rows(ctx));

        Map<String, Object> out = map();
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
        Map<String, Object> m = map();
        m.put("model", props.model());
        m.put("baseUrl", props.baseUrl());
        m.put("numCtx", props.numCtx());
        m.put("maxSteps", props.maxSteps());
        m.put("timeBudgetMs", props.timeBudget().toMillis());
        m.put("tokenBudget", props.tokenBudget());
        m.put("skillRouting", props.skillRouting());
        // 审批策略是"这个实例到底有多危险"的第一眼信息，缺了它只能去翻启动参数
        m.put("approvalMode", props.approvalMode());
        m.put("workspaceRoot", props.workspaceRoot());
        m.put("tools", registry.specs().stream().map(t -> t.name()).toList());
        m.put("mcp", mcpManager.status());
        return m;
    }

    public record RunRequest(String sessionId, String message, String runId) {
    }
}
