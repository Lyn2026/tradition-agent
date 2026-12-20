package local.tradition.llm;

import java.util.List;

/**
 * 一次模型调用的结果。toolCalls 为空表示模型给出了最终回答。
 */
public record ChatResult(
        String content,
        List<ChatMessage.ToolCall> toolCalls,
        int promptTokens,
        int completionTokens,
        long latencyMs,
        int reasoningTokens
) {
    public ChatResult {
        if (content == null) content = "";
        if (toolCalls == null) toolCalls = List.of();
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
