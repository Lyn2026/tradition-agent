package local.tradition.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * MCP 客户端配置，对应 application.yml 的 agent.mcp.*。
 *
 * 一个 server 有两种接法，二选一：
 *   url       → Streamable HTTP，连一个已经在跑的服务（跨进程/跨机器都行）
 *   command   → stdio，agent 启动时把 server 当子进程拉起来
 * 两个都给时用 url。都不给的条目会被跳过并打 warn。
 */
@ConfigurationProperties(prefix = "agent.mcp")
public record McpProperties(boolean enabled, List<Server> servers) {

    /**
     * @param name    server 标识，会进工具名（mcp_&lt;name&gt;__&lt;tool&gt;），起短一点好让模型拼对
     * @param url     Streamable HTTP 端点，如 http://127.0.0.1:8107/mcp
     * @param command 可执行文件，如 java / npx / python（stdio 模式用）
     * @param args    命令参数（stdio 模式用）
     * @param timeout 单次 tools/call 的超时，null 用 30s
     */
    public record Server(String name, String url, String command, List<String> args, Duration timeout) {
        public Server {
            args = args == null ? List.of() : args;
            timeout = (timeout == null || timeout.isZero() || timeout.isNegative())
                    ? Duration.ofSeconds(30) : timeout;
        }

        public boolean isHttp() {
            return url != null && !url.isBlank();
        }
    }

    public McpProperties {
        servers = servers == null ? List.of() : servers;
    }
}
