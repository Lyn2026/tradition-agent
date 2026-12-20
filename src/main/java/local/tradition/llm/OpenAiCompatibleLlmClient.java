package local.tradition.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import local.tradition.config.AgentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * OpenAI 兼容 /chat/completions 接入。
 *
 * <p>和 {@link OllamaLlmClient} 有三处协议差异，都不是风格问题，写错了直接 400：
 * <ol>
 *   <li>tool_calls 的 arguments 必须是 <b>JSON 字符串</b>，Ollama 那边要的是对象；</li>
 *   <li>每条 tool 消息必须带 tool_call_id，指回 assistant 里那次调用；</li>
 *   <li>没有 num_ctx / think 这些 Ollama 私有字段，窗口由上游模型决定。</li>
 * </ol>
 *
 * <p>本项目的 ChatMessage 不带调用 id（Ollama 不需要），所以这里按"顺序对齐"来补：
 * 每遇到 assistant.toolCalls 就按下标生成 call_N 并压栈，随后遇到的 tool 消息依次弹栈配对。
 * 只要 Agent 循环保证"assistant 的 N 个调用后面紧跟 N 条 tool 结果"，映射就是正确的；
 * 配对不上时退化成 call_unknown 而不是抛异常——宁可让上游报一个清楚的错，
 * 也不要在客户端把整轮对话静默吞掉。
 */
@Component
@ConditionalOnProperty(prefix = "agent", name = "provider", havingValue = "openai")
public class OpenAiCompatibleLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient.class);

    private final AgentProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(15))
            .proxy(HttpClient.Builder.NO_PROXY)
            .build();

    public OpenAiCompatibleLlmClient(AgentProperties props) {
        this.props = props;
        if (props.apiKey() == null || props.apiKey().isBlank()) {
            log.warn("provider=openai 但没配 agent.api-key / ZHIPU_API_KEY / OPENAI_API_KEY，调用会被网关拒绝");
        }
        log.info("模型接入：OpenAI 兼容协议 {}（model={}）", endpoint(), props.model());
    }

    /** 允许 base-url 写成 http://host:3001 或 http://host:3001/v1，两种都补成同一个终点。 */
    private String endpoint() {
        String base = props.baseUrl().replaceAll("/+$", "");
        if (base.endsWith("/v1")) return base + "/chat/completions";
        return base + "/v1/chat/completions";
    }

    @Override
    public ChatResult chat(List<ChatMessage> messages, List<ToolSpec> tools) {
        long t0 = System.currentTimeMillis();

        ObjectNode body = mapper.createObjectNode();
        body.put("model", props.model());
        body.put("stream", false);
        body.put("temperature", props.temperature());
        body.set("messages", messagesNode(messages));
        if (tools != null && !tools.isEmpty()) {
            body.set("tools", toolsNode(tools));
            body.put("tool_choice", "auto");
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(endpoint()))
                .header("Content-Type", "application/json")
                .timeout(props.requestTimeout())
                .POST(HttpRequest.BodyPublishers.ofString(write(body), StandardCharsets.UTF_8));
        if (props.apiKey() != null && !props.apiKey().isBlank()) {
            builder.header("Authorization", "Bearer " + props.apiKey());
        }

        HttpResponse<String> resp;
        try {
            resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new LlmException("调用模型失败（" + endpoint() + "）：" + e.getMessage(), e);
        }
        if (resp.statusCode() != 200) {
            throw new LlmException("模型返回 HTTP " + resp.statusCode() + "：" + truncate(resp.body(), 800));
        }
        return parse(resp.body(), System.currentTimeMillis() - t0);
    }

    // ---------------- 请求序列化 ----------------

    private ArrayNode messagesNode(List<ChatMessage> messages) {
        ArrayNode arr = mapper.createArrayNode();
        Deque<String> pendingIds = new ArrayDeque<>();
        int seq = 0;

        for (ChatMessage m : messages) {
            ObjectNode n = arr.addObject();
            n.put("role", m.role());

            if ("tool".equals(m.role())) {
                String id = pendingIds.pollFirst();
                n.put("tool_call_id", id == null ? "call_unknown" : id);
                n.put("content", m.content() == null ? "" : m.content());
                if (m.toolName() != null && !m.toolName().isBlank()) {
                    n.put("name", m.toolName());
                }
                continue;
            }

            // assistant 的 content 允许为空串，但不能是 JSON null
            n.put("content", m.content() == null ? "" : m.content());

            if (m.hasToolCalls()) {
                ArrayNode calls = n.putArray("tool_calls");
                for (ChatMessage.ToolCall tc : m.toolCalls()) {
                    String id = "call_" + (seq++);
                    pendingIds.addLast(id);
                    ObjectNode c = calls.addObject();
                    c.put("id", id);
                    c.put("type", "function");
                    ObjectNode fn = c.putObject("function");
                    fn.put("name", tc.name());
                    // 关键差异：这里必须是字符串，传对象会被上游按 400 拒掉
                    fn.put("arguments", tc.argumentsJson());
                }
            }
        }
        return arr;
    }

    private ArrayNode toolsNode(List<ToolSpec> tools) {
        ArrayNode arr = mapper.createArrayNode();
        for (ToolSpec t : tools) {
            ObjectNode n = arr.addObject();
            n.put("type", "function");
            ObjectNode fn = n.putObject("function");
            fn.put("name", t.name());
            fn.put("description", t.description());
            fn.set("parameters", mapper.valueToTree(t.parameters()));
        }
        return arr;
    }

    // ---------------- 响应解析 ----------------

    private ChatResult parse(String raw, long latencyMs) {
        JsonNode root;
        try {
            root = mapper.readTree(raw);
        } catch (Exception e) {
            throw new LlmException("模型响应不是合法 JSON：" + truncate(raw, 300), e);
        }
        JsonNode msg = root.path("choices").path(0).path("message");
        String content = msg.path("content").asText("");
        int reasoningTokens = root.path("usage")
                .path("completion_tokens_details")
                .path("reasoning_tokens")
                .asInt(0);

        List<ChatMessage.ToolCall> calls = new ArrayList<>();

        JsonNode toolCalls = msg.path("tool_calls");
        if (toolCalls.isArray()) {
            for (JsonNode tc : toolCalls) {
                JsonNode fn = tc.path("function");
                String name = fn.path("name").asText("");
                if (name.isBlank()) continue;
                JsonNode args = fn.path("arguments");
                String argsJson = args.isTextual() ? args.asText() : args.toString();
                calls.add(new ChatMessage.ToolCall(name, argsJson));
            }
        }
        int promptTokens = root.path("usage").path("prompt_tokens").asInt(0);
        int completionTokens = root.path("usage").path("completion_tokens").asInt(0);

        log.debug("llm turn: {}ms, content={} chars, toolCalls={}", latencyMs, content.length(), calls);
        return new ChatResult(content, calls, promptTokens, completionTokens, latencyMs,reasoningTokens);
    }

    // ---------------- 小工具 ----------------

    private String write(Object node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            throw new LlmException("请求序列化失败：" + e.getMessage(), e);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
