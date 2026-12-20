package local.tradition.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import local.tradition.config.McpProperties;
import local.tradition.llm.ToolSpec;
import local.tradition.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 客户端：把 mcp server 的工具挂进 ToolRegistry。两种传输都支持：
 *   Streamable HTTP —— 连一个已经在跑的服务（配置 url）
 *   stdio          —— agent 启动时把 server 拉成子进程（配置 command + args）
 * 对上层完全一致：远端工具和本地工具在 ToolRegistry 里同构，AgentRunner 不知道 MCP 存在。
 *
 * 关键约束（都能在实测里踩到）：
 *   1. 连不上必须降级 —— 单个 server 挂了只记 WARN，不能把整个 agent 拖死不启动。
 *   2. 工具名要加前缀 —— mcp 工具和本地 8 个工具可能重名，用 mcp_&lt;server&gt;__&lt;tool&gt; 隔离。
 *   3. 失败包成 "ERROR: ..." —— 和本地工具同一约定，让模型自己看错误纠正。
 *
 * 它只负责"把远端工具变成看上去像本地工具的东西"，AgentRunner 完全不知道 MCP 的存在。
 */
@Component
public class McpClientManager {

    private static final Logger log = LoggerFactory.getLogger(McpClientManager.class);

    private final McpProperties props;
    private final ToolRegistry tools;
    private final ObjectMapper mapper = new ObjectMapper();

    /** server 名 -> 已初始化的同步客户端 */
    private final Map<String, McpSyncClient> clients = new LinkedHashMap<>();
    /** 暴露给模型的工具名 -> server 名，卸载和排查用 */
    private final Map<String, String> toolOrigin = new LinkedHashMap<>();

    public McpClientManager(McpProperties props, ToolRegistry tools) {
        this.props = props;
        this.tools = tools;
    }

    @PostConstruct
    public void start() {
        if (!props.enabled()) {
            log.info("MCP 客户端未启用（agent.mcp.enabled=false）");
            return;
        }
        if (props.servers().isEmpty()) {
            log.info("MCP 已启用但没有配置 server");
            return;
        }
        // 外层兜底必须是 Throwable，不能只 catch Exception：
        // 实测踩到过 NoClassDefFoundError（Jackson 版本不匹配），它是 Error 不是 Exception，
        // catch(Exception) 接不住，会一路抛到 Spring 把整个应用打掉。
        try {
            for (McpProperties.Server server : props.servers()) {
                connect(server);
            }
        } catch (Throwable t) {
            log.warn("MCP 初始化异常，已整体跳过（本地工具不受影响）：{}: {}", t.getClass().getSimpleName(), t.getMessage());
        }
    }

    private void connect(McpProperties.Server server) {
        long t0 = System.currentTimeMillis();
        try {
            McpClientTransport transport;
            if (server.isHttp()) {
                // Streamable HTTP：连一个已经跑着的服务，不碰进程。跨机器也这样接。
                transport = HttpClientStreamableHttpTransport.builder(server.url())
                        .jsonMapper(McpJsonDefaults.getMapper())
                        .connectTimeout(server.timeout())
                        .build();
            } else {
                if (server.command() == null || server.command().isBlank()) {
                    log.warn("MCP server [{}] 既没有 url 也没有 command，已跳过", server.name());
                    return;
                }
                ServerParameters params = ServerParameters.builder(server.command())
                        .args(server.args())
                        .build();
                StdioClientTransport stdio = new StdioClientTransport(params, McpJsonDefaults.getMapper());
                // server 的 stderr 只能进日志，绝不能回到 stdout/协议流
                stdio.setStdErrorHandler(line -> log.debug("[mcp:{}] {}", server.name(), line));
                transport = stdio;
            }

            McpSyncClient client = McpClient.sync(transport)
                    .clientInfo(new McpSchema.Implementation("tradition-agent", "0.1"))
                    .requestTimeout(server.timeout())
                    .build();
            client.initialize();

            int n = 0;
            for (McpSchema.Tool tool : client.listTools().tools()) {
                String exposed = "mcp_" + server.name() + "__" + tool.name();
                tools.registerExternal(
                        new ToolSpec(exposed, tool.description(), tool.inputSchema()),
                        "mcp:" + server.name(),
                        argsJson -> call(server.name(), client, tool.name(), argsJson));
                toolOrigin.put(exposed, server.name());
                n++;
            }
            clients.put(server.name(), client);
            log.info("MCP server [{}] 已连接：{} 个工具，耗时 {} ms", server.name(), n, System.currentTimeMillis() - t0);
        } catch (Throwable e) {
            // 同上：NoClassDefFoundError 之类是 Error，必须一起接住，单个 server 失败只降级
            log.warn("MCP server [{}] 连接失败，已跳过（不影响本地工具）：{}: {}",
                    server.name(), e.getClass().getSimpleName(), e.getMessage());
        }
    }

    /** 转发一次 tools/call。异常一律转成 ERROR 文本，交给模型自纠。 */
    private String call(String server, McpSyncClient client, String toolName, String argsJson) {
        Map<String, Object> args = Map.of();
        if (argsJson != null && !argsJson.isBlank()) {
            try {
                args = mapper.readValue(argsJson, new TypeReference<Map<String, Object>>() {});
            } catch (Exception e) {
                return "ERROR: 参数不是合法 JSON：" + argsJson;
            }
        }
        try {
            McpSchema.CallToolResult result = client.callTool(new McpSchema.CallToolRequest(toolName, args));
            StringBuilder sb = new StringBuilder();
            for (McpSchema.Content content : result.content()) {
                if (content instanceof McpSchema.TextContent text) {
                    sb.append(text.text());
                } else {
                    sb.append(content);
                }
            }
            String body = sb.length() == 0 ? "OK" : sb.toString();
            return Boolean.TRUE.equals(result.isError()) ? "ERROR: " + body : body;
        } catch (Exception e) {
            log.warn("MCP 调用失败 [{} / {}]：{}", server, toolName, e.getMessage());
            return "ERROR: MCP 工具 " + toolName + " 调用失败：" + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /** 给 /api/agent/info 用的状态快照。 */
    public List<Map<String, Object>> status() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (McpProperties.Server server : props.servers()) {
            McpSyncClient client = clients.get(server.name());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", server.name());
            item.put("connected", client != null);
            item.put("transport", server.isHttp() ? "http" : "stdio");
            item.put("url", server.url());
            item.put("command", server.command());
            if (client != null) {
                item.put("serverInfo", client.getServerInfo() == null ? null : client.getServerInfo().name());
                item.put("tools", toolOrigin.entrySet().stream()
                        .filter(e -> e.getValue().equals(server.name()))
                        .map(Map.Entry::getKey)
                        .toList());
            }
            out.add(item);
        }
        return out;
    }

    @PreDestroy
    public void stop() {
        clients.forEach((name, client) -> {
            try {
                client.closeGracefully();
                log.info("MCP server [{}] 已关闭", name);
            } catch (Exception e) {
                log.warn("关闭 MCP server [{}] 失败：{}", name, e.getMessage());
            }
        });
        clients.clear();
    }

    /**
     * 重连所有 server，不重启 agent。
     *
     * 为什么需要：Streamable HTTP 的会话状态在服务端，server 一重启 session 就没了，
     * 客户端再调会报 "MCP session with server terminated"，而且 SDK 不会自动重新 initialize。
     * 改 server 代码 → 重打包 → 重启 server → 调一次 reload 就行，agent 不用动。
     *
     * stdio 模式也用得上：server 进程意外死了，同样能靠这个重新拉起来。
     */
    public synchronized void reload() {
        log.info("MCP 重连开始：先卸载旧工具，再重新握手");
        stop();
        // 旧工具必须摘掉：否则连不上时模型还能看到它们，调了才发现 404
        for (String exposed : List.copyOf(toolOrigin.keySet())) {
            tools.unregisterExternal(exposed);
        }
        toolOrigin.clear();
        start();
    }
}
