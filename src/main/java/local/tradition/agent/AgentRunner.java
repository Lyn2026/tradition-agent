package local.tradition.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import local.tradition.config.AgentProperties;
import local.tradition.llm.ChatMessage;
import local.tradition.llm.ChatResult;
import local.tradition.llm.LlmClient;
import local.tradition.memory.ConversationMemory;
import local.tradition.run.CancellationToken;
import local.tradition.skill.Skill;
import local.tradition.skill.SkillRegistry;
import local.tradition.skill.SkillTools;
import local.tradition.tool.ToolRegistry;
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
 * <p>
 * system + 历史 + 本次输入
 * → 模型（带工具清单）
 * → 有 tool_calls：执行工具，结果作为 tool 消息回填，继续下一轮
 * → 没有 tool_calls：这就是最终回答，结束
 * <p>
 * 四道出口，全部收敛到 close() 之外的两个 return：
 * ANSWER        模型给出最终回答（正常路径）
 * MAX_STEPS     轮数上限
 * TIME_BUDGET   墙钟预算
 * TOKEN_BUDGET  token 预算
 * <p>
 * 后三个是熔断：纯轮数上限挡不住"8 轮 × 每轮 30K prompt"的 token 雪崩，
 * 也挡不住"8 轮 × 每次工具 60s 超时"的长挂，所以墙钟和 token 各加一道闸。
 */
@Component
public class AgentRunner {

    private static final Logger log = LoggerFactory.getLogger(AgentRunner.class);
    private static final int PREVIEW = 400;
    /**
     * 工具结果进记忆时，超过这个字符数就存指针而不是原文（指针约 150 字符，短于它就没必要压）。
     */
    private static final int MEMORY_INLINE_MAX = 200;
    private static final int TAIL_TOOL_RESULTS = 3;
    /**
     * trace 文件名时间戳。到毫秒，避免同一秒内两次 run 覆盖同一份 trace。
     */
    private static final DateTimeFormatter DATE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private final LlmClient llm;
    private final ToolRegistry registry;
    private final ConversationMemory memory;
    private final SkillRegistry skills;
    private final SkillTools skillTools;
    private final AgentProperties props;
    private final String systemPrompt;

    /**
     * 每个会话"最近一次真正发给模型的 messages"快照。
     *
     * <p>为什么要在跑完之后留着：记忆只反映"存了什么"，看不到"这一轮到底送了什么"。
     * 排查预算问题时要对照两边——比如记忆 6500 字符，而请求 9000 字符，
     * 差的那部分可能是 system、技能正文、或本轮还没回收的工具结果。
     */
    private final Map<String, List<ChatMessage>> lastContext = new ConcurrentHashMap<>();

    /**
     * 单轮 prompt 的峰值。累计值（promptTokens 总和）看不出"哪一轮差点撑爆窗口"，
     * 而最后一轮的上下文往往已经被指针化、比峰值小得多——只用 lastContext 会严重低估风险。
     */
    private final Map<String, Integer> peakPrompt = new ConcurrentHashMap<>();

    /**
     * 每个会话的重复调用守卫。按 session 存是为了并发安全（同进程可能同时跑多个会话），
     * 但每次 run 开始都会 reset——上一轮用户需求里的"读了这个文件"不能判死这一轮。
     */
    private final Map<String, RepeatGuard> repeatGuards = new ConcurrentHashMap<>();

    private static final BiConsumer<String, Object> NOOP = (k, v) -> {};

    @Autowired
    ObjectMapper objectMapper;

    public AgentRunner(LlmClient llm, ToolRegistry registry, ConversationMemory memory, SkillRegistry skills, SkillTools skillTools, AgentProperties props, ResourceLoader resourceLoader) {
        this.llm = llm;
        this.registry = registry;
        this.memory = memory;
        this.skills = skills;
        this.skillTools = skillTools;
        this.props = props;
        this.systemPrompt = loadPrompt(resourceLoader, props.systemPrompt()) + "\n\n工作区根目录：" + props.workspaceRoot();
    }

    /**
     * 500ms 不要显示成 "0s"。
     */
    private static String human(java.time.Duration d) {
        long ms = d.toMillis();
        return ms < 1000 ? ms + "ms" : d.toSeconds() + "s";
    }

    private static String loadPrompt(ResourceLoader loader, String location) {
        try {
            Resource res = loader.getResource(location);
            return new String(res.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (Exception e) {
            log.warn("system prompt 读取失败（{}），使用内置默认值：{}", location, e.getMessage());
            return "你是运行在本地的任务 Agent。需要真实数据时必须调用工具，禁止编造；用中文简洁作答。";
        }
    }

    private static String preview(String s) {
        if (s == null) return "";
        String flat = s.replaceAll("\\s+", " ").strip();
        return flat.length() <= PREVIEW ? flat : flat.substring(0, PREVIEW) + "…";
    }

    public AgentResult run(String sessionId, String userInput) {
        return run(sessionId, userInput, CancellationToken.none(), NOOP);
    }

    public AgentResult run(String sessionId, String userInput, CancellationToken token) {
        return run(sessionId, userInput, token, NOOP);
    }
    public AgentResult run(String sessionId, String userInput, CancellationToken token, BiConsumer<String, Object> events) {
        // 工具方法只描述业务入参，session 这类基础设施信息走 ThreadLocal，别塞进 JSON Schema 给模型看
        RunContext.setSession(sessionId);
        try {
            return doRun(sessionId, userInput, token, events);
        } finally {
            RunContext.clear();
        }
    }

    /**
     * 最近一次真正发给模型的 messages（第 0 条是 system）。
     * 只读快照，供调试端点对照"记忆里有什么"和"实际送了什么"。
     */
    public List<ChatMessage> lastContext(String sessionId) {
        return lastContext.getOrDefault(sessionId, List.of());
    }
    // ---------------- 收尾 ----------------

    /**
     * 该会话单轮 prompt 的峰值 token 数。
     */
    public int peakPromptTokens(String sessionId) {
        return peakPrompt.getOrDefault(sessionId, 0);
    }

    // ---------------- 内部 ----------------

    private AgentResult doRun(String sessionId, String userInput, CancellationToken token,BiConsumer<String,Object> events) {
        long started = System.currentTimeMillis();

        // 重复守卫每次 run 重置。阈值由 maxSteps 推出，不是独立魔法数：
        // 一次失败要 2 轮（写 + 跑），能容下的次数上限是 maxSteps/2，再留 1 轮收尾。
        RepeatGuard guard = repeatGuards.computeIfAbsent(sessionId, k -> new RepeatGuard(props.maxSteps()));
        guard.reset();

        // 记忆为空 = 这是新会话，上一轮加载的技能正文不可能还在上文里。
        // 但 SkillTools 里"本会话已加载过"的记录是进程级 Map，会把结论带进新会话，
        // 于是 load_skill 回一句"已加载过"、模型拿不到任何规则，只能靠工具名瞎猜
        // ——实测它会去 run_shell 连续试 6 轮直到 MAX_STEPS。所以这里必须清掉记录。
        if (memory.history(sessionId).isEmpty()) {
            skillTools.forget(sessionId);
        }

        // 技能分三路进上下文，优先级从高到低：
        //   1. 用户显式点名 @skill / /skill —— 一定生效，不看路由配置、不看触发词
        //   2. 触发词命中 —— skill-routing=auto 时启用（弱模型兜底，非通用做法）
        //   3. 渐进披露 —— system 只放 name + 一句话，模型自己决定调 load_skill（主流做法）
        List<Skill> explicit = skills.mentioned(userInput);
        List<Skill> preloaded = new ArrayList<>(explicit);
        if (preloaded.isEmpty() && !"model".equals(props.skillRouting())) {
            preloaded.addAll(skills.match(userInput));
        }
        StringBuilder sys = new StringBuilder(systemPrompt).append(skills.catalogText());
        for (Skill s : preloaded) {
            sys.append("\n【已命中技能 ").append(s.name()).append("，本次任务必须遵守其规则】\n").append(s.body()).append("\n【该技能正文已在上方给出，禁止再调用 load_skill 加载 ").append(s.name()).append("】\n");
        }

        // 记忆里被折叠掉的轮次压成结构化摘要，挂在 system 末尾。
        // 放 system 而不是 user：摘要里含工具输出的片段，若以 user 身份回来，
        // 那段文字会被模型当成"指令"对待（这是 prompt injection 的一条通道）。
        String memSummary = memory.summaryText(sessionId);
        if (!memSummary.isBlank()) sys.append("\n\n").append(memSummary);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system(sys.toString()));
        messages.addAll(memory.history(sessionId));
        messages.add(ChatMessage.user(userInput));
        memory.append(sessionId, ChatMessage.user(userInput));

        List<AgentResult.TraceStep> steps = new ArrayList<>();
        for (Skill s : preloaded) {
            // step=0 表示"模型还没开始就发生的动作"，别和第一轮模型调用混在一起
            steps.add(new AgentResult.TraceStep(0, "skill", s.name(), explicit.contains(s) ? "用户显式指定" : "triggers 命中：" + s.triggers(), preview(s.body()), 0, null, s.body().length(), 0, 0, 0));
            events.accept("skill", Map.of(
                    "name", s.name(),
                    "reason", explicit.contains(s) ? "用户显式指定" : "triggers 命中",
                    "chars", s.body().length()));

        }
        int promptTokens = 0;
        int completionTokens = 0;
        // 思考 token 单独累计：它已计入 completion，但没有任何产物，成本结构里必须能单独看见
        int reasoningTokens = 0;
        int usedTokens = 0;
        String lastContent = "";

        // turns = 已完成的模型调用次数：检查点 A 本轮模型还没调（step-1），检查点 B 已调过（step）
        for (int step = 1; step <= props.maxSteps(); step++) {

            if (token.isCancelled()) {
                return close(sessionId, "CANCELLED", lastContent, steps, step - 1, promptTokens, completionTokens, reasoningTokens, started);
            }
            // 闸门 1：墙钟。放在调用模型之前，避免"已经超时还再打一次请求"
            long elapsed = System.currentTimeMillis() - started;
            if (elapsed > props.timeBudget().toMillis()) {
                return close(sessionId, "TIME_BUDGET", lastContent, steps, step - 1, promptTokens, completionTokens, reasoningTokens, started);
            }
            // 闸门 2：token 预算（按累计 prompt + completion 算，宁可早停）
            if (usedTokens > props.tokenBudget()) {
                return close(sessionId, "TOKEN_BUDGET", lastContent, steps, step - 1, promptTokens, completionTokens, reasoningTokens, started);
            }

            // 指针化：把"已消费 + 可重取"的工具结果换成指针。
            // 必须放在发请求之前、且重复调用幂等（已指针化的内容长度小于阈值，不会二次处理）。
            // 放这儿而不是工具返回处，是因为同一轮里模型正要拿这条结果做决策，不能当轮抽走。
            int reclaimed = ToolResultPointer.apply(messages, props.pointerMinChars(), props.pointerKeepRecent());
            if (reclaimed > 0) {
                log.info("[turn {}] 指针化回收 {} 字符（约 {} tokens）", step, reclaimed, reclaimed * 55 / 100);
            }

            ChatResult r = llm.chat(messages, registry.specs());
            // 快照必须在 chat 之后立刻存：下一轮 messages 还会追加 tool 结果，
            // 存晚了就会把"第 N+1 轮的输入"记成"第 N 轮的输入"。
            lastContext.put(sessionId, List.copyOf(messages));
            peakPrompt.merge(sessionId, r.promptTokens(), Math::max);
            // 单轮 prompt 一定要单独打：累计值看不出第几轮开始逼近窗口
            log.info("[turn {}] prompt={} completion={} tools={} msgs={}", step, r.promptTokens(), r.completionTokens(), r.hasToolCalls() ? r.toolCalls().size() : 0, messages.size());
            promptTokens += r.promptTokens();
            completionTokens += r.completionTokens();
            reasoningTokens += r.reasoningTokens();
            usedTokens = promptTokens + completionTokens;
            lastContent = r.content() == null ? "" : r.content();

            steps.add(new AgentResult.TraceStep(step, "model", props.model(), "messages=" + messages.size() + ", tools=" + registry.specs().size() + ", elapsed=" + elapsed + "ms", preview(r.hasToolCalls() ? r.toolCalls().toString() : r.content()), r.latencyMs(), null, r.content().length(), r.promptTokens(), r.completionTokens(), r.reasoningTokens()));
            events.accept("turn", Map.of(
                                    "step", step,
                                    "promptTokens", r.promptTokens(),
                                    "completionTokens", r.completionTokens(),
                                    "tools", r.hasToolCalls() ? r.toolCalls().size() : 0,
                                    "elapsedMs", elapsed));
            if (!r.hasToolCalls()) {
                String answer = r.content() == null ? "" : r.content().strip();
                memory.append(sessionId, ChatMessage.assistant(answer));
                repeatGuards.remove(sessionId);
                AgentResult agentResult = new AgentResult(answer, true, "ANSWER", step, steps, promptTokens, completionTokens, reasoningTokens, System.currentTimeMillis() - started);
                this.log2Json(agentResult);
                return agentResult;
            }

            // 回填 assistant 的 tool_calls，模型才知道自己上一轮决定了什么
            messages.add(ChatMessage.assistant(r.content(), r.toolCalls()));
            // 记忆里也要成对留：只留 tool 不留 tool_calls，下一轮重建就有孤立的 tool 消息；
            // 只留 tool_calls 不留 tool，配对同样残缺。
            memory.append(sessionId, ChatMessage.assistant(r.content(), r.toolCalls()));

            int executed = 0;
            for (ChatMessage.ToolCall call : r.toolCalls()) {

                if (token.isCancelled()) {
                    for (int i = executed; i < r.toolCalls().size(); i++) {
                        ChatMessage.ToolCall skip = r.toolCalls().get(i);
                        memory.append(sessionId, ChatMessage.tool("已取消：该工具未执行", skip.name()));
                    }
                    return close(sessionId, "CANCELLED", lastContent, steps, step, promptTokens, completionTokens, reasoningTokens, started);
                    // 直接 return 而不是 break：break 出去还要再判一次，容易写出"少了半轮"的 steps
                }
                // 来源要在调用前查：MCP 工具可能在调用期间被卸载，查晚了会拿到 null
                String source = registry.sourceOf(call.name());
                long t = System.currentTimeMillis();
                String output = registry.invoke(call.name(), call.argumentsJson());
                long cost = System.currentTimeMillis() - t;

                // 重复检测放在"拿到结果之后"：判等要看结果摘要，而不只是参数——
                // 实测同一脚本的 4 个版本参数各不相同，只有"同目标 + 同结果"才认得出来。
                int rawChars = output.length();
                String stop = guard.observe(call.name(), call.argumentsJson(), output);
                if (stop != null) {
                    log.warn("[turn {}] 重复调用中止：{}（原始输出 {} 字符）", step, call.name(), rawChars);
                    output = stop;
                }

                messages.add(ChatMessage.tool(output, call.name()));
                // 记忆是"唯一真相"，不能让它被一次 read_file 灌进 8000 字符：
                // 长结果只存指针（正文在磁盘上，1ms 就能重读），短结果存原文（指针反而更长且更没用）。
                //
                // 必须过 retrievable 白名单：之前这里直接调 pointer()，导致 run_shell 的输出
                // 也被写成"需要正文请重新调用该工具"——而重跑一条命令会重复写文件/删目录/发请求。
                // 不可重取的工具宁可让原文占预算，也不能给模型一个会执行副作用的提示。
                String forMemory = (output.length() > MEMORY_INLINE_MAX && ToolResultPointer.retrievable(call.name())) ? ToolResultPointer.pointer(call.name(), call.argumentsJson(), output) : output;
                memory.append(sessionId, ChatMessage.tool(forMemory, call.name()));

                steps.add(new AgentResult.TraceStep(step, "tool", call.name(), preview(call.argumentsJson()), preview(output), cost, source, output.length(), 0, 0, 0));
                events.accept("tool", Map.of(
                                        "step", step,
                                        "name", call.name(),
                                        "source", source,
                                        "costMs", cost,
                                        "chars", output.length()));
                // 打真实字符数而不是 preview：preview 折行了，看不出工具输出把窗口吃了多少
                log.info("[turn {}] {} [{}] -> {}ms, output {} chars", step, call.name(), source, cost, output.length());
                // 计数必须在结果写进 memory 之后自增，否则取消时会把已执行的 call 再补一条"未执行"，
                // 一个 call 对应两条 tool 结果，配对从"少了"变成"多了"，OpenAI 协议下 tool_call_id 照样错位
                executed++;
            }
        }

        return close(sessionId, "MAX_STEPS", lastContent, steps, props.maxSteps(), promptTokens, completionTokens, reasoningTokens, started);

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

    /**
     * 熔断收尾：不再返回一句干巴巴的"未完成"，而是把模型最后一轮输出 + 最近几条工具结果
     * 一起交给调用方——否则用户看不出它到底卡在哪一步、已经拿到了什么。
     *
     * <p>返回给调用方的完整兜底文案**不写进记忆**：它是系统状态而不是对话内容，
     * 混进历史会让下一轮模型以为"上一轮真的这么回答过"。
     *
     * <p>但记忆里必须留一条**极简占位**。原因：user 消息在进循环前就写进记忆了，
     * 如果这里什么都不写，下一轮重建出来就是"两条 user 消息连在一起"——
     * 模型看到一个从没被回答过的问题，还会以为是自己漏答了。
     */
    private AgentResult close(String sessionId, String reason, String lastContent, List<AgentResult.TraceStep> steps, int turns, int promptTokens, int completionTokens, int reasoningTokens, long started) {
        String hint = switch (reason) {
            case "MAX_STEPS" -> "已达到最大轮数（" + props.maxSteps() + "）";
            case "TIME_BUDGET" -> "已超过时间预算（" + human(props.timeBudget()) + "）";
            case "TOKEN_BUDGET" -> "已超过 token 预算（" + props.tokenBudget() + "）";
            case "CANCELLED" -> "已被调用方取消";
            default -> "任务中断";
        };

        StringBuilder sb = new StringBuilder(hint).append("，任务未完成。");
        if (lastContent != null && !lastContent.isBlank()) {
            sb.append("\n\n模型最后一轮输出：").append(lastContent.strip());
        }

        List<AgentResult.TraceStep> toolSteps = steps.stream().filter(s -> "tool".equals(s.kind())).toList();
        if (!toolSteps.isEmpty()) {
            sb.append("\n\n最近工具结果：");
            int from = Math.max(0, toolSteps.size() - TAIL_TOOL_RESULTS);
            for (int i = from; i < toolSteps.size(); i++) {
                AgentResult.TraceStep t = toolSteps.get(i);
                sb.append("\n- ").append(t.name()).append(": ").append(t.output());
            }
        }

        String answer = sb.toString();
        // 记忆里只留这一句：让 user 后面有个 assistant，下一轮重建不会出现两条 user 相连
        memory.append(sessionId, ChatMessage.assistant("（本轮未完成：" + hint + "）"));
        repeatGuards.remove(sessionId);
        log.warn("熔断收尾 reason={} turns={}", reason, turns);

        AgentResult agentResult = new AgentResult(answer, false, reason, turns, steps, promptTokens, completionTokens, reasoningTokens, System.currentTimeMillis() - started);

        this.log2Json(agentResult);
        return agentResult;
    }
}
