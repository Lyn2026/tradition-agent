package local.tradition.run;

import local.tradition.agent.AgentResult;
import local.tradition.llm.ChatMessage;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 事件日志重放出来的"执行到哪了"。
 *
 * <p>messages 不含 system（system 每次现拼：技能正文 + 摘要都会变，存下来反而是旧的）。
 * user 在第 0 条，后面 assistant/tool 严格成对——配对由日志的写入顺序保证，不靠推断。
 */
public record ReplayState(
        String sessionId,
        String userInput,
        long startedEpochMs,
        List<ChatMessage> messages,              // 不含 system；user 在第 0 条
        List<AgentResult.TraceStep> steps,       // 已完成的 model/tool 步骤，续跑后要接在后面
        int lastTurn,                            // 最后一个 CHAT_RESULT 的 turn
        List<ChatMessage.ToolCall> pendingCalls, // 该轮模型给出的全部 toolCalls（可能已执行了一部分）
        int executedInTurn,                      // 该轮已执行的个数 = 连续 TOOL_RESULT 的条数
        String lastContent,                      // 最后一条 assistant 的 content（close 兜底文案要用）
        int promptTokens, int completionTokens, int reasoningTokens,
        boolean ended, String finishReason,
        List<String> skillNames,
        Map<String, ApprovalRecord> approvals ) {                // 命中过哪些技能：续跑时按名字重注入正文

    /** 崩溃点在模型调用中间/工具执行中间，两种情况都算"未结束"。 */
    public boolean resumable() {
        return !ended && awaitingApproval()==null;
    }

    public ApprovalRecord awaitingApproval() {
        // TODO(你)：遍历 approvals.values()，返回第一个 pending() 的；没有返回 null
        Collection<ApprovalRecord> values = approvals.values();
        for(ApprovalRecord record: values){
            if (record.pending()) {
                return record;
            }
        }
        return null;
    }

    /** 这次 (turn, callIndex) 有没有许可证或被拒记录。 */
    public ApprovalRecord approvalAt(int turn, int callIndex) {
        // TODO(你)：approvals.get(ApprovalRecord.key(turn, callIndex))
        return approvals.get(ApprovalRecord.key(turn, callIndex));
    }
}
