package local.tradition.llm;

import java.util.List;

/**
 * 统一消息结构。与 OpenAI chat 协议对齐：role ∈ {system, user, assistant, tool}。
 * toolCalls 只出现在 assistant 消息上；tool 消息带 content（工具返回值）+ toolName。
 *
 * <p>toolName 只用于本地上下文管理（判断哪些结果可重取、能指针化），
 * 不会写进请求体——OllamaLlmClient.messagesNode 只读 role/content/toolCalls。
 */
public record ChatMessage(String role, String content, List<ToolCall> toolCalls, String toolName) {

    /** 模型发起的一次工具调用。argumentsJson 保持原始 JSON 文本，空参数为 "{}"。 */
    public record ToolCall(String name, String argumentsJson) {
        public ToolCall {
            if (argumentsJson == null || argumentsJson.isBlank()) argumentsJson = "{}";
        }
        @Override
        public String toString() {
            return name + "(" + argumentsJson + ")";
        }
    }

    public ChatMessage {
        if (toolCalls == null) toolCalls = List.of();
    }

    /** 三参兼容构造：system/user/assistant 以及旧调用点都不用关心 toolName。 */
    public ChatMessage(String role, String content, List<ToolCall> toolCalls) {
        this(role, content, toolCalls, null);
    }

    /** 内容替换（指针化用）：role / toolCalls / toolName 保持不变。 */
    public ChatMessage withContent(String newContent) {
        return new ChatMessage(role, newContent, toolCalls, toolName);
    }

    public static ChatMessage system(String content) {
        return new ChatMessage("system", content, List.of());
    }

    public static ChatMessage user(String content) {
        return new ChatMessage("user", content, List.of());
    }

    public static ChatMessage assistant(String content) {
        return new ChatMessage("assistant", content == null ? "" : content, List.of());
    }

    public static ChatMessage assistant(String content, List<ToolCall> toolCalls) {
        return new ChatMessage("assistant", content == null ? "" : content, toolCalls);
    }

    public static ChatMessage tool(String content) {
        return new ChatMessage("tool", content == null ? "" : content, List.of(), null);
    }

    /** 带工具名的 tool 消息：上下文裁剪依赖它判断"这份结果还能不能重新拿到"。 */
    public static ChatMessage tool(String content, String toolName) {
        return new ChatMessage("tool", content == null ? "" : content, List.of(), toolName);
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
