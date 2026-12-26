package local.tradition.run;

import local.tradition.agent.AgentResult;
import local.tradition.llm.ChatMessage;
import local.tradition.tool.ToolSideEffect;
import local.tradition.util.Texts;
import lombok.extern.slf4j.Slf4j;

import java.util.*;

/**
 * 事件日志 -> ReplayState。纯函数，不碰磁盘、不碰网络，所以是最容易写单测的一段。
 *
 * <p>定位规则只有四种（其余都是细节）：
 * <pre>
 * 尾部                        结论
 * RUN_END                     ended=true -> 不能续（409）
 * CHAT_RESULT(turn=N) + 0 条 TOOL   从 callIndex=0 执行该轮工具
 * CHAT_RESULT(turn=N) + k 条 TOOL   只执行 k..size-1，已执行的绝不重跑
 * 没有 CHAT_RESULT            崩在模型调用中 -> 从 turn=1 重调（唯一允许重算的地方）
 * </pre>
 *
 * <p>注意 preview 只影响 steps 里给人看的摘要，不参与恢复判断，所以这里允许粗一点。
 */
@Slf4j
public final class RunReplay {

    private RunReplay() {
    }

    public static ReplayState replay(List<RunEvent> events) {
        Map<String, ApprovalRecord> approvals = new LinkedHashMap<>();
        Map<String, String> keyById = new HashMap<>();
        String sessionId = "default";
        String userInput = "";
        long started = 0L;
        boolean ended = false;
        String finishReason = null;

        List<ChatMessage> messages = new ArrayList<>();
        List<AgentResult.TraceStep> steps = new ArrayList<>();
        Set<String> skillNames = new LinkedHashSet<>();

        int lastTurn = 0;
        List<ChatMessage.ToolCall> pendingCalls = List.of();
        int executedInTurn = 0;
        String lastContent = "";
        int promptTokens = 0, completionTokens = 0, reasoningTokens = 0;

        for (RunEvent e : events) {
            if (e == null || e.type() == null) continue;
            Map<String, Object> d = e.data() == null ? Map.of() : e.data();

            switch (e.type()) {
                case RunEvent.RUN_START -> {
                    sessionId = str(d.get("sessionId"), "default");
                    userInput = str(d.get("user"), str(d.get("userInput"), ""));
                    started = num(d.get("startedEpochMs"));
                    // user 必须在 messages 第 0 条：它不进 CHAT_RESULT，只能从 RUN_START 补
                    messages.add(ChatMessage.user(userInput));
                }
                case RunEvent.SKILL -> skillNames.add(str(d.get("name"), ""));

                case RunEvent.CHAT_RESULT -> {
                    int turn = (int) num(d.get("turn"));
                    String content = str(d.get("content"), "");
                    List<ChatMessage.ToolCall> calls = toolCalls(d.get("toolCalls"));

                    // 崩溃在 chat 中时日志里没有这条；有了就说明"模型这一轮已经给出结论"
                    messages.add(ChatMessage.assistant(content, calls));
                    lastTurn = turn;
                    pendingCalls = calls;
                    executedInTurn = 0;
                    lastContent = content;

                    int pt = (int) num(d.get("promptTokens"));
                    int ct = (int) num(d.get("completionTokens"));
                    int rt = (int) num(d.get("reasoningTokens"));
                    promptTokens += pt;
                    completionTokens += ct;
                    reasoningTokens += rt;

                    steps.add(new AgentResult.TraceStep(turn, "model", str(d.get("model"), "model"),
                            "resume: messages=" + messages.size(), Texts.preview(content),
                            (long) num(d.get("latencyMs")), null, 0, pt, ct, rt));
                }

                case RunEvent.TOOL_RESULT -> {
                    int turn = (int) num(d.get("turn"));
                    int callIndex = (int) num(d.get("callIndex"));
                    String name = str(d.get("name"), "");
                    String output = str(d.get("output"), "");
                    String source = d.get("source") == null ? null : str(d.get("source"), null);

                    messages.add(ChatMessage.tool(output, name));
                    // 连续执行语义：callIndex 是 0 基的，执行完第 k 个，下一次从 k+1 开始
                    executedInTurn = callIndex + 1;

                    steps.add(AgentResult.TraceStep.tool(turn, name, null, output,
                            (long) num(d.get("costMs")), source));
                }
                 case RunEvent.APPROVAL_PENDING -> {
                     int turn = (int) num(d.get("turn"));
                     int callIndex = (int) num(d.get("callIndex"));
                     String id = str(d.get("approvalId"), "");
                     String key = ApprovalRecord.key(turn, callIndex);
                     keyById.put(id, key);
                     approvals.put(key, new ApprovalRecord(
                             id, turn, callIndex,
                             str(d.get("tool"), ""),
                             str(d.get("arguments"), "{}"),          // 原样，不 canonical
                             parseSideEffect(d.get("sideEffect")),   // 字符串 -> enum，未知按 EXEC
                             str(d.get("reason"), ""),
                             null, null, null));                     // decision/by/note 尚不存在
                 }
                 case RunEvent.APPROVAL_RESULT -> {
                     String id = str(d.get("approvalId"), "");
                     String key = keyById.get(id);
                     if (key == null) {
                         log.warn("审批结果找不到对应的 PENDING：{}", id);
                         break;
                     }
                     ApprovalRecord old = approvals.get(key);
                     approvals.put(key, new ApprovalRecord(old.approvalId(), old.turn(), old.callIndex(),
                             old.tool(), old.arguments(), old.sideEffect(), old.reason(),
                             str(d.get("decision"), ApprovalRecord.REJECTED),
                             str(d.get("by"), ""),
                             str(d.get("note"), "")));
                 }
                case RunEvent.RUN_END -> {
                    ended = true;
                    finishReason = str(d.get("finishReason"), "UNKNOWN");
                }

                default -> {
                    // 未知事件一律忽略：Step3 会加 WAITING_APPROVAL，那时再在这里开分支
                }
            }
        }

        return new ReplayState(sessionId, userInput, started, messages, steps,
                lastTurn, pendingCalls, executedInTurn, lastContent,
                promptTokens, completionTokens, reasoningTokens,
                ended, finishReason, List.copyOf(skillNames),approvals);
    }

    /** toolCalls 在日志里是 [{name, arguments}]，转回 ChatMessage.ToolCall。 */
    private static List<ChatMessage.ToolCall> toolCalls(Object raw) {
        if (raw == null) return List.of();
        List<ChatMessage.ToolCall> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                String name = m.get("name") == null ? "" : String.valueOf(m.get("name"));
                String args = m.get("arguments") == null ? "{}" : String.valueOf(m.get("arguments"));
                if (name.isBlank()) continue;
                out.add(new ChatMessage.ToolCall(name, args));
            }
        }
        return out;
    }

    private static String str(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }

    private static long num(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return 0L;
        try {
            return Long.parseLong(String.valueOf(o));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static ToolSideEffect parseSideEffect(Object raw) {
        if (raw == null) {
            return ToolSideEffect.EXEC;
        }
        try {
            return ToolSideEffect.valueOf(String.valueOf(raw).strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            log.warn("未知的 sideEffect 取值：{}，按 EXEC 处理", raw);
            return ToolSideEffect.EXEC;
        }
    }
}
