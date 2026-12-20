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
import java.util.ArrayList;
import java.util.List;

/**
 * Ollama 原生 /api/chat 接入（Nanbeige 本地跑法）。
 *
 * 两个实测关键点：
 * 1. think=false 必须显式传，否则模型会把推理过程吐到 content 里；
 * 2. HttpClient 必须 NO_PROXY，否则系统代理会把 127.0.0.1 也代理走。
 */
@Component
@ConditionalOnProperty(prefix = "agent", name = "provider", havingValue = "ollama", matchIfMissing = true)
public class OllamaLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OllamaLlmClient.class);

    private final AgentProperties props;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .proxy(HttpClient.Builder.NO_PROXY)
            .build();

    public OllamaLlmClient(AgentProperties props) {
        this.props = props;
    }

    @Override
    public ChatResult chat(List<ChatMessage> messages, List<ToolSpec> tools) {
        long t0 = System.currentTimeMillis();
        ObjectNode body = mapper.createObjectNode();
        body.put("model", props.model());
        body.put("stream", false);
        body.put("think", props.think());
        body.set("messages", messagesNode(messages));

        ObjectNode options = body.putObject("options");
        options.put("temperature", props.temperature());
        options.put("num_ctx", props.numCtx());

        if (tools != null && !tools.isEmpty()) {
            body.set("tools", toolsNode(tools));
        }

        HttpRequest req = HttpRequest.newBuilder(URI.create(props.baseUrl() + "/api/chat"))
                .header("Content-Type", "application/json")
                .timeout(props.requestTimeout())
                .POST(HttpRequest.BodyPublishers.ofString(write(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new LlmException("调用模型失败（" + props.baseUrl() + "）：" + e.getMessage(), e);
        }
        if (resp.statusCode() != 200) {
            throw new LlmException("模型返回 HTTP " + resp.statusCode() + "：" + truncate(resp.body(), 500));
        }
        return parse(resp.body(), System.currentTimeMillis() - t0);
    }

    // ---------------- 请求序列化 ----------------

    private ArrayNode messagesNode(List<ChatMessage> messages) {
        ArrayNode arr = mapper.createArrayNode();
        for (ChatMessage m : messages) {
            ObjectNode n = arr.addObject();
            n.put("role", m.role());
            if (!m.hasToolCalls()) {
                n.put("content", m.content() == null ? "" : m.content());
                continue;
            }
            // 带 tool_calls 的 assistant 消息：Ollama 要求 arguments 回填为对象而不是字符串
            n.put("content", m.content() == null ? "" : m.content());
            ArrayNode calls = n.putArray("tool_calls");
            for (ChatMessage.ToolCall tc : m.toolCalls()) {
                ObjectNode call = calls.addObject();
                ObjectNode fn = call.putObject("function");
                fn.put("name", tc.name());
                fn.set("arguments", readJsonOrEmpty(tc.argumentsJson()));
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
        JsonNode msg = root.path("message");
        String content = msg.path("content").asText("");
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
        int promptTokens = root.path("prompt_eval_count").asInt(0);
        int completionTokens = root.path("eval_count").asInt(0);

        log.debug("llm turn: {}ms, content={} chars, toolCalls={}", latencyMs, content.length(), calls);
        return new ChatResult(content, calls, promptTokens, completionTokens, latencyMs,0);
    }

    // ---------------- 小工具 ----------------

    private String write(Object node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            throw new LlmException("请求序列化失败：" + e.getMessage(), e);
        }
    }

    private JsonNode readJsonOrEmpty(String json) {
        try {
            JsonNode n = mapper.readTree(json);
            return n == null ? mapper.createObjectNode() : n;
        } catch (Exception e) {
            return mapper.createObjectNode();
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
