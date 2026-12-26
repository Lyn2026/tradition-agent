package local.tradition.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import local.tradition.config.AgentProperties;
import local.tradition.llm.ChatMessage;
import local.tradition.llm.ChatResult;
import local.tradition.llm.LlmClient;
import local.tradition.memory.ConversationMemory;
import local.tradition.run.CancellationToken;
import local.tradition.run.ReplayState;
import local.tradition.run.RunEvent;
import local.tradition.run.RunReplay;
import local.tradition.run.RunStore;
import local.tradition.skill.Skill;
import local.tradition.skill.SkillRegistry;
import local.tradition.skill.SkillTools;
import local.tradition.tool.ToolRegistry;
import local.tradition.util.Texts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * 核心 Agent 循环（经典 ReAct / function-calling loop）：
 *
 * <pre>
 * system + 历史 + 本次输入
 *   → 模型（带工具清单）
 *   → 有 tool_calls：执行工具，结果作为 tool 消息回填，继续下一轮
 *   → 没有 tool_calls：这就是最终回答，结束
 * </pre>
 *
 * 出口只有两类：正常回答走 {@link #answer}，其余（MAX_STEPS / TIME_BUDGET / TOKEN_BUDGET /
 * CANCELLED）全走 {@link #close}。后三个是熔断：纯轮数上限挡不住"8 轮 × 每轮 30K prompt"的
 * token 雪崩，也挡不住"8 轮 × 每次工具 60s 超时"的长挂。
 *
 * <p><b>分工</b>：本类只做编排（拼上下文、跑循环、收口）；一次 run 的可变状态在 {@link RunCtx}；
 * 一个 turn 内的工具调用全在 {@link ToolCalls}。本类不留成员级的 run 状态。
 */
@Component
public class AgentRunner {

    private static final Logger log = LoggerFactory.getLogger(AgentRunner.class);
    private static final int TAIL_TOOL_RESULTS = 3;
    /** trace 文件名时间戳。到毫秒，避免同一秒内两次 run 覆盖同一份 trace。 */
    private static final DateTimeFormatter DATE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private final LlmClient llm;
    private final ToolRegistry registry;
    /** 一个 turn 内的工具调用（闸门/执行/跳过/暂停）都在它里面。 */
    private final ToolCalls toolCalls;
    private final ConversationMemory memory;
    private final SkillRegistry skills;
    private final SkillTools skillTools;
    private final AgentProperties props;
    private final String systemPrompt;
    private final RunStore runStore;

    /**
     * 每个会话"最近一次真正发给模型的 messages"快照：记忆只反映"存了什么"，
     * 排查预算问题时要能对照"到底送了什么"（差额通常来自 system + 技能正文 + 未回收的工具结果）。
     */
    private final Map<String, List<ChatMessage>> lastContext = new ConcurrentHashMap<>();

    /**
     * 单轮 prompt 的峰值。累计值看不出"哪一轮差点撑爆窗口"，
     * 而最后一轮往往已被指针化、比峰值小得多——只看 lastContext 会严重低估风险。
     */
    private final Map<String, Integer> peakPrompt = new ConcurrentHashMap<>();

    /**
     * 每个会话的重复调用守卫。按 session 存是为了并发安全，每次 run 开始都 reset
     * ——上一轮需求里的"读了这个文件"不能判死这一轮。
     */
    private final Map<String, RepeatGuard> repeatGuards = new ConcurrentHashMap<>();

    @Autowired
    ObjectMapper objectMapper;

    public AgentRunner(LlmClient llm, ToolRegistry registry, ConversationMemory memory, SkillRegistry skills,
                       SkillTools skillTools, AgentProperties props, ResourceLoader resourceLoader, RunStore runStore) {
        this.llm = llm;
        this.registry = registry;
        this.memory = memory;
        this.skills = skills;
        this.skillTools = skillTools;
        this.props = props;
        this.systemPrompt = loadPrompt(resourceLoader, props.systemPrompt()) + "\n\n工作区根目录：" + props.workspaceRoot();
        this.runStore = runStore;
        this.toolCalls = new ToolCalls(registry, memory, props);
    }

    // ==================== 入口 ====================

    /**
     * 跑一次新 run。
     *
     * <p>runId 必须由调用方传。早先有 3 个自动生成 {@code adhoc-} 前缀的重载，
     * 结果事件日志文件名、registry 的 key、DELETE /runs/{runId} 用的 id 是三个不同的值
     * ——取消永远 404、resume 找不到文件。现在只留这一个入口。
     */
    public AgentResult run(String runId, String sessionId, String userInput, CancellationToken token,
                           BiConsumer<String, Object> events) {
        return withSession(sessionId, () -> doLoop(runId, sessionId, userInput, token, events, null));
    }

    /**
     * 断点续跑：日志 → ReplayState → 与 run 共用**同一个** doLoop。
     * 不另写一份循环，否则两份实现一定会在"检查点 / 兜底文案 / steps 编号"上走偏。
     *
     * <p>没有事件日志 → IllegalArgumentException（controller 转 404）；
     * 日志里已有 RUN_END → IllegalStateException（controller 转 409）。
     */
    public AgentResult resume(String runId, CancellationToken token, BiConsumer<String, Object> events) {
        List<RunEvent> ev = runStore.load(runId);
        if (ev.isEmpty()) {
            throw new IllegalArgumentException("run 不存在（没有事件日志）：" + runId);
        }
        ReplayState st = RunReplay.replay(ev);
        if (!st.resumable()) {
            throw new IllegalStateException("run 已结束（" + st.finishReason() + "），无需续跑");
        }
        return withSession(st.sessionId(),
                () -> doLoop(runId, st.sessionId(), st.userInput(), token, events, st));
    }

    /**
     * session 走 ThreadLocal 而不是第 N 个参数：工具方法只描述业务入参，
     * 把 session 塞进 JSON Schema 给模型看既浪费上下文又引导它乱填。
     * 入口有两个（run / resume），set/clear 必须成对，所以收在一处。
     */
    private AgentResult withSession(String sessionId, java.util.function.Supplier<AgentResult> body) {
        RunContext.setSession(sessionId);
        try {
            return body.get();
        } finally {
            RunContext.clear();
        }
    }

    /** 最近一次真正发给模型的 messages（第 0 条是 system）。只读快照，供调试端点用。 */
    public List<ChatMessage> lastContext(String sessionId) {
        return lastContext.getOrDefault(sessionId, List.of());
    }

    /** 该会话单轮 prompt 的峰值 token 数。 */
    public int peakPromptTokens(String sessionId) {
        return peakPrompt.getOrDefault(sessionId, 0);
    }

    // ==================== 主循环 ====================

    /**
     * 新 run（st == null）与续跑（st != null）共用**同一个循环体**：续跑只是把 messages /
     * steps / 计数器 / 起始 turn 从日志恢复，循环语义一个字不改。
     */
    private AgentResult doLoop(String runId, String sessionId, String userInput, CancellationToken token,
                               BiConsumer<String, Object> events, ReplayState st) {
        // 阈值由 maxSteps 推出，不是独立魔法数：一次失败要 2 轮（写 + 跑），
        // 能容下的次数上限是 maxSteps/2，再留 1 轮收尾。
        RepeatGuard guard = repeatGuards.computeIfAbsent(sessionId, k -> new RepeatGuard(props.maxSteps()));
        guard.reset();

        // 记忆为空 = 新会话，上一轮加载的技能正文不可能还在上文里；但 SkillTools 的
        // "本会话已加载过"是进程级 Map，会把结论带进新会话——模型只能靠工具名瞎猜，
        // 实测它会 run_shell 连试 6 轮直到 MAX_STEPS。所以必须清掉记录。
        if (memory.history(sessionId).isEmpty()) {
            skillTools.forget(sessionId);
        }

        // F1：墙钟预算只算"本次尝试"，所以起点取当前时刻，不用 st.startedEpochMs()。
        // 用原始启动时刻的话停摆时间也算钱：实测拿两天前的日志续跑，一进门就判 TIME_BUDGET，
        // 模型一次都没被调用。想知道 run 一共活了多久，看 RUN_START 与 RUN_END 的 ts 差。
        RunCtx ctx = new RunCtx(runId, sessionId, token, events, runStore, System.currentTimeMillis(), guard);

        if (st == null) {
            beginFresh(ctx, userInput);
        } else {
            restore(ctx, st);
        }

        // 续跑时先把"断点那一轮没跑完的工具"补完：已执行的绝不重跑，executedInTurn 就是起点。
        // 必须在进主循环之前，否则下一轮模型看到的是"assistant 说调了两个工具、只有一个结果"。
        if (!ctx.pendingCalls.isEmpty() && ctx.executedInTurn < ctx.pendingCalls.size()) {
            AgentResult stop = handle(ctx,
                    toolCalls.process(ctx, ctx.pendingCalls, ctx.firstStep - 1, ctx.executedInTurn, st::approvalAt));
            if (stop != null) return stop;
        }

        // turns = 已完成的模型调用次数：检查点 A 本轮模型还没调（step-1），检查点 B 已调过（step）
        for (int step = ctx.firstStep; step <= props.maxSteps(); step++) {

            if (ctx.cancelled()) {
                return close(ctx, "CANCELLED", step - 1);
            }
            // 闸门 1：墙钟。放在调用模型之前，避免"已经超时还再打一次请求"
            long elapsed = ctx.elapsedMs();
            if (elapsed > props.timeBudget().toMillis()) {
                return close(ctx, "TIME_BUDGET", step - 1);
            }
            // 闸门 2：token 预算（按累计 prompt + completion 算，宁可早停）
            if (ctx.usedTokens > props.tokenBudget()) {
                return close(ctx, "TOKEN_BUDGET", step - 1);
            }

            reclaimPointers(ctx, step);

            ChatResult r = llm.chat(ctx.messages, registry.specs());
            recordChat(ctx, r, step, elapsed);

            if (!r.hasToolCalls()) {
                return answer(ctx, step, r.content());
            }

            // 回填 assistant 的 tool_calls，模型才知道自己上一轮决定了什么。
            // 记忆里也要成对留：只留 tool 会有孤立的 tool 消息，只留 tool_calls 配对同样残缺。
            ctx.messages.add(ChatMessage.assistant(r.content(), r.toolCalls()));
            memory.append(sessionId, ChatMessage.assistant(r.content(), r.toolCalls()));

            ctx.executedInTurn = 0;
            // 主循环没有许可证（都是第一次跑）：查许可证恒返回 null，与续跑共用同一条闸门逻辑
            AgentResult stop = handle(ctx, toolCalls.process(ctx, r.toolCalls(), step, 0, (turn, idx) -> null));
            if (stop != null) return stop;
        }

        return close(ctx, "MAX_STEPS", props.maxSteps());
    }

    /**
     * ToolCalls.Halt → 结果。工具层只回答"停不停"，收尾文案统一在这里生成：
     * 暂停用工具层已构造好的结果（补一条 trace），取消走 close。
     */
    private AgentResult handle(RunCtx ctx, ToolCalls.Halt halt) {
        if (halt == null) return null;
        if (halt.result() != null) {
            log2Json(halt.result());
            return halt.result();
        }
        return close(ctx, halt.closeReason(), halt.turns());
    }

    // ==================== 上下文（新 run / 续跑） ====================

    /**
     * 新 run：技能分三路进上下文，优先级从高到低：
     * ① 用户显式点名 @skill / /skill —— 一定生效，不看路由配置、不看触发词；
     * ② 触发词命中 —— skill-routing=auto 时启用（弱模型兜底，非通用做法）；
     * ③ 渐进披露 —— system 只放 name + 一句话，模型自己决定调 load_skill（主流做法）。
     */
    private void beginFresh(RunCtx ctx, String userInput) {
        List<Skill> explicit = skills.mentioned(userInput);
        List<Skill> preloaded = new ArrayList<>(explicit);
        if (preloaded.isEmpty() && !"model".equals(props.skillRouting())) {
            preloaded.addAll(skills.match(userInput));
        }

        ctx.messages.add(ChatMessage.system(systemFor(ctx.sessionId, preloaded)));
        ctx.messages.addAll(memory.history(ctx.sessionId));
        ctx.messages.add(ChatMessage.user(userInput));
        memory.append(ctx.sessionId, ChatMessage.user(userInput));

        // RUN_START 放在 append(user) 之后：日志要能重放出 messages 的第 0 条 user
        runStore.start(ctx.runId, ctx.sessionId, userInput, ctx.started);

        for (Skill s : preloaded) {
            boolean byUser = explicit.contains(s);
            String reason = byUser ? "用户显式指定" : "triggers 命中";
            // step=0 表示"模型还没开始就发生的动作"，别和第一轮模型调用混在一起
            ctx.steps.add(AgentResult.TraceStep.skill(s.name(),
                    byUser ? reason : reason + "：" + s.triggers(), s.body()));
            // 日志与 SSE 是同一份 payload（前端要 name/reason/chars），走 emit 保证两边不可能不一致
            ctx.emit(RunEvent.SKILL, Map.of("name", s.name(), "reason", reason, "chars", s.body().length()));
        }
    }

    /** 续跑：状态从日志恢复，system 现拼。 */
    private void restore(RunCtx ctx, ReplayState st) {
        // 记忆只补"还没有的那一段"：新进程 history 为空 → 全量 append；
        // 同进程重复调用时已有一份，按 size 从后补，避免 user 被追加两次。
        int from = memory.history(ctx.sessionId).size();
        for (int i = from; i < st.messages().size(); i++) {
            memory.append(ctx.sessionId, st.messages().get(i));
        }

        // 技能正文按日志里的名字重注入：续跑不会再解析一次用户输入，
        // 日志里记了什么就注入什么，否则同一个 run 前后两次请求的 system 会是两个版本。
        List<Skill> injected = new ArrayList<>();
        for (String name : st.skillNames()) {
            skills.byName(name).ifPresentOrElse(injected::add,
                    () -> log.warn("续跑：技能 {} 已不存在，跳过正文注入（日志里记录过，但磁盘上删了）", name));
        }

        ctx.messages.add(ChatMessage.system(systemFor(ctx.sessionId, injected)));
        ctx.messages.addAll(st.messages());

        ctx.steps.addAll(st.steps());
        ctx.promptTokens = st.promptTokens();
        ctx.completionTokens = st.completionTokens();
        ctx.reasoningTokens = st.reasoningTokens();
        ctx.usedTokens = ctx.promptTokens + ctx.completionTokens;
        ctx.lastContent = st.lastContent();
        ctx.firstStep = st.lastTurn() + 1;
        ctx.pendingCalls = st.pendingCalls();
        ctx.executedInTurn = st.executedInTurn();
        log.info("续跑 run={} turn 从 {} 开始，messages={}，断点那轮 pendingCalls={} 已执行 {}",
                ctx.runId, ctx.firstStep, ctx.messages.size(), ctx.pendingCalls.size(), ctx.executedInTurn);
    }

    /**
     * system = 基础提示 + 技能目录 + 命中技能正文 + 记忆摘要。
     *
     * <p>新 run 与续跑共用：注入哪些技能来路不同（本轮命中 / 日志里的名字），拼法必须一致。
     * <p>摘要放 system 而不是 user：摘要里含工具输出片段，以 user 身份回来会被当成指令
     * 对待（prompt injection 的一条通道）。
     */
    private String systemFor(String sessionId, List<Skill> injected) {
        StringBuilder sys = new StringBuilder(systemPrompt).append(skills.catalogText());
        for (Skill s : injected) {
            sys.append(skillBlock(s));
        }
        String memSummary = memory.summaryText(sessionId);
        if (!memSummary.isBlank()) {
            sys.append("\n\n").append(memSummary);
        }
        return sys.toString();
    }

    /**
     * 技能正文注入的固定措辞。新 run 与续跑必须共用这一份：
     * 两处各写一遍，同一次 run 前后两次请求的 system 就会出现两个版本，模型行为跟着变。
     */
    private static String skillBlock(Skill s) {
        return "\n【已命中技能 " + s.name() + "，本次任务必须遵守其规则】\n" + s.body()
                + "\n【该技能正文已在上方给出，禁止再调用 load_skill 加载 " + s.name() + "】\n";
    }

    // ==================== 收尾 ====================

    /** 模型给出最终回答（正常路径）。 */
    private AgentResult answer(RunCtx ctx, int turn, String content) {
        String text = content == null ? "" : content.strip();
        memory.append(ctx.sessionId, ChatMessage.assistant(text));
        return complete(ctx, result(ctx, text, true, "ANSWER", turn));
    }

    /**
     * 熔断收尾：不是一句干巴巴的"未完成"，而是把模型最后一轮输出 + 最近几条工具结果一起给
     * 调用方——否则用户看不出它卡在哪、已经拿到了什么。
     *
     * <p>完整兜底文案**不写进记忆**：它是系统状态而不是对话内容，混进历史会让下一轮模型
     * 以为"上一轮真的这么回答过"。但必须留一条**极简占位**：user 消息进循环前就写进记忆了，
     * 什么都不写的话下一轮重建就是"两条 user 连在一起"，模型会以为自己漏答。
     */
    private AgentResult close(RunCtx ctx, String reason, int turns) {
        String hint = switch (reason) {
            case "MAX_STEPS" -> "已达到最大轮数（" + props.maxSteps() + "）";
            case "TIME_BUDGET" -> "已超过时间预算（" + Texts.human(props.timeBudget()) + "）";
            case "TOKEN_BUDGET" -> "已超过 token 预算（" + props.tokenBudget() + "）";
            case "CANCELLED" -> "已被调用方取消";
            default -> "任务中断";
        };

        StringBuilder sb = new StringBuilder(hint).append("，任务未完成。");
        if (ctx.lastContent != null && !ctx.lastContent.isBlank()) {
            sb.append("\n\n模型最后一轮输出：").append(ctx.lastContent.strip());
        }

        List<AgentResult.TraceStep> toolSteps = ctx.steps.stream().filter(s -> "tool".equals(s.kind())).toList();
        if (!toolSteps.isEmpty()) {
            sb.append("\n\n最近工具结果：");
            for (int i = Math.max(0, toolSteps.size() - TAIL_TOOL_RESULTS); i < toolSteps.size(); i++) {
                AgentResult.TraceStep t = toolSteps.get(i);
                sb.append("\n- ").append(t.name()).append(": ").append(t.output());
            }
        }

        memory.append(ctx.sessionId, ChatMessage.assistant("（本轮未完成：" + hint + "）"));
        log.warn("熔断收尾 reason={} turns={}", reason, turns);

        return complete(ctx, result(ctx, sb.toString(), false, reason, turns));
    }

    /** 结果对象的唯一构造点：9 个字段里 5 个恒等于 ctx 上的账，在各收尾点手抄就是漏字段。 */
    private static AgentResult result(RunCtx ctx, String answer, boolean ok, String reason, int turns) {
        return new AgentResult(answer, ok, reason, turns, ctx.steps,
                ctx.promptTokens, ctx.completionTokens, ctx.reasoningTokens, ctx.elapsedMs());
    }

    /**
     * 收口：落 RUN_END + 写 trace 文件 + 清本会话的重复守卫。
     *
     * <p>这三件事原来散在 4 个 return 点各写一遍（finish + log2Json），漏一个就是
     * "日志有 RUN_END、trace 目录里没有这次 run"，或者守卫带着上一轮的记忆跑崩下一轮。
     * 收在这里之后不可能漏。注意待批路径**不**走这里（暂停不能写 RUN_END）。
     */
    private AgentResult complete(RunCtx ctx, AgentResult r) {
        repeatGuards.remove(ctx.sessionId);
        runStore.append(ctx.runId, RunEvent.RUN_END, Map.of(
                "finishReason", r.finishReason(), "turns", r.turns(), "answer", r.answer(),
                "promptTokens", r.promptTokens(), "completionTokens", r.completionTokens(),
                "reasoningTokens", r.reasoningTokens(), "latencyMs", r.latencyMs()));
        log2Json(r);
        return r;
    }

    private void log2Json(AgentResult result) {
        Path dir = Path.of(props.workspaceRoot()).getParent().resolve("docs/trace");
        // 必须带时间戳到毫秒：空 formatter 会输出空串，所有 trace 都叫 trace-.json 互相覆盖
        String name = "trace-" + LocalDateTime.now().format(DATE_STAMP) + ".json";
        try {
            Files.createDirectories(dir);
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(dir.resolve(name).toFile(), result);
        } catch (Exception e) {
            // trace 是旁路：落盘失败只降级为日志，绝不能连累本次 run 的返回值
            log.warn("trace 落盘失败（{}）：{}", dir, e.getMessage());
        }
    }

    // ==================== 每轮的两件小事 ====================

    /**
     * 指针化：把"已消费 + 可重取"的工具结果换成指针。
     *
     * <p>必须放在发请求之前、且重复调用幂等（已指针化的内容长度小于阈值，不会二次处理）。
     * 放这儿而不是工具返回处，是因为同一轮里模型正要拿这条结果做决策，不能当轮抽走。
     */
    private void reclaimPointers(RunCtx ctx, int step) {
        int reclaimed = ToolResultPointer.apply(ctx.messages, props.pointerMinChars(), props.pointerKeepRecent());
        if (reclaimed > 0) {
            log.info("[turn {}] 指针化回收 {} 字符（约 {} tokens）", step, reclaimed, reclaimed * 55 / 100);
        }
    }

    /** 模型一轮的回答：落日志 → 记快照与计数 → 追加 steps → 推 SSE。顺序别换。 */
    private void recordChat(RunCtx ctx, ChatResult r, int turn, long elapsed) {
        String content = r.content() == null ? "" : r.content();
        List<ChatMessage.ToolCall> calls = r.toolCalls();

        // CHAT_RESULT 必须在"执行任何工具之前"落盘：崩溃后才知道模型决定了什么。
        // 存字段而不是整个 ChatResult 对象：日志要能长期读，别把类结构焊进去。
        runStore.append(ctx.runId, RunEvent.CHAT_RESULT, Map.of(
                "turn", turn,
                "model", props.model(),
                "content", content,
                "toolCalls", calls.stream()
                        .map(c -> Map.of("name", c.name(), "arguments", c.argumentsJson()))
                        .toList(),
                "promptTokens", r.promptTokens(),
                "completionTokens", r.completionTokens(),
                "reasoningTokens", r.reasoningTokens(),
                "latencyMs", r.latencyMs()));

        // 快照必须在 chat 之后立刻存：下一轮 messages 还会追加 tool 结果，
        // 存晚了就会把"第 N+1 轮的输入"记成"第 N 轮的输入"。
        lastContext.put(ctx.sessionId, List.copyOf(ctx.messages));
        peakPrompt.merge(ctx.sessionId, r.promptTokens(), Math::max);
        // 单轮 prompt 一定要单独打：累计值看不出第几轮开始逼近窗口
        log.info("[turn {}] prompt={} completion={} tools={} msgs={}",
                turn, r.promptTokens(), r.completionTokens(), calls.size(), ctx.messages.size());

        ctx.promptTokens += r.promptTokens();
        ctx.completionTokens += r.completionTokens();
        ctx.reasoningTokens += r.reasoningTokens();
        ctx.usedTokens = ctx.promptTokens + ctx.completionTokens;
        ctx.lastContent = content;

        ctx.steps.add(new AgentResult.TraceStep(turn, "model", props.model(),
                "messages=" + ctx.messages.size() + ", tools=" + registry.specs().size() + ", elapsed=" + elapsed + "ms",
                Texts.preview(!calls.isEmpty() ? calls.toString() : content),
                r.latencyMs(), null, content.length(),
                r.promptTokens(), r.completionTokens(), r.reasoningTokens()));
        ctx.events.accept("turn", Map.of(
                "step", turn,
                "promptTokens", r.promptTokens(),
                "completionTokens", r.completionTokens(),
                "tools", calls.size(),
                "elapsedMs", elapsed));
    }

    // ==================== 纯函数 ====================

    private static String loadPrompt(ResourceLoader loader, String location) {
        try {
            Resource res = loader.getResource(location);
            return new String(res.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (Exception e) {
            log.warn("system prompt 读取失败（{}），使用内置默认值：{}", location, e.getMessage());
            return "你是运行在本地的任务 Agent。需要真实数据时必须调用工具，禁止编造；用中文简洁作答。";
        }
    }
}
