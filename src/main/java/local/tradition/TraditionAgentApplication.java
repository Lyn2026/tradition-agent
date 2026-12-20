package local.tradition;

import local.tradition.config.AgentProperties;
import local.tradition.config.McpProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * 传统（单 Agent、function-calling 循环）Agent 骨架。
 *
 * 结构：
 *   llm     —— 模型接入层（Ollama /api/chat，OpenAI 同构的 tool_calls 协议）
 *   tool    —— 声明式工具层（@AgentTool / @ToolParam → JSON Schema，反射调用）
 *   agent   —— ReAct 循环（模型决策 → 调工具 → 结果回填 → 直到无 tool_call）
 *   memory  —— 会话记忆（滑动窗口，只存 user/assistant 文本）
 *   web     —— HTTP 入口（同步运行 + 工具清单 + 会话重置）
 *
 * 启动：mvn spring-boot:run
 * 调用：POST http://127.0.0.1:8088/api/agent/run  {"sessionId":"s1","message":"..."}
 */
@SpringBootApplication
@EnableConfigurationProperties({AgentProperties.class, McpProperties.class})
public class TraditionAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(TraditionAgentApplication.class, args);
    }
}
