package local.tradition.llm;

import java.util.Map;

/**
 * 提供给模型看的工具声明（OpenAI tools[].function 同构）。
 * parameters 是 JSON Schema 对象。
 */
public record ToolSpec(String name, String description, Map<String, Object> parameters) {
}
