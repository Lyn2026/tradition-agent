package local.tradition.llm;

import java.util.List;

/**
 * 模型接入抽象。换成 vLLM / OpenAI 兼容网关只需提供新的实现，
 * Agent 循环与工具层完全不动。
 */
public interface LlmClient {

    /**
     * @param messages 完整上下文（含 system）
     * @param tools    本轮暴露的工具清单，可为空
     */
    ChatResult chat(List<ChatMessage> messages, List<ToolSpec> tools);
}
