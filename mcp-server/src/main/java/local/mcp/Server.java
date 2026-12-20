package local.mcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 最小可用的 MCP server，同一套工具支持两种传输：
 *
 *   java -jar mcp-http-server.jar            → Streamable HTTP，默认 http://127.0.0.1:8107/mcp
 *   java -jar mcp-http-server.jar 9000       → Streamable HTTP，指定端口
 *   java -jar mcp-http-server.jar stdio      → stdio（客户端通过管道拉起本进程）
 *
 * 传输只是"消息怎么进来"的差别，工具定义、handler、协议版本协商完全共用一套。
 */
public final class Server {

    private static final int DEFAULT_PORT = 8107;
    private static final String ENDPOINT = "/mcp";
    private static final String SERVER_NAME = "tradition-mcp";
    private static final String SERVER_VERSION = "0.1.0";
    private static final String INSTRUCTIONS = "演示用的最小 MCP server，提供 echo / add / now 三个工具。";

    public static void main(String[] args) throws Exception {
        // Windows 控制台默认 GBK，中文日志会乱码；stdio 下这一步更是必须的
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8));

        if (args.length > 0 && "stdio".equalsIgnoreCase(args[0])) {
            runStdio();
            return;
        }
        int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;
        runHttp(port);
    }

    // ---------------- Streamable HTTP ----------------

    private static void runHttp(int port) throws Exception {
        // server 侧的 Streamable HTTP 实现是个 servlet，得有个容器装它。
        // 用嵌入式 Tomcat 而不是 Spring：server 越薄，越能说明 MCP server 技术栈随便选。
        var transport = HttpServletStreamableServerTransportProvider.builder()
                .jsonMapper(McpJsonDefaults.getMapper())
                .mcpEndpoint(ENDPOINT)
                .build();

        Path baseDir = Files.createTempDirectory("mcp-tomcat-");
        Tomcat tomcat = new Tomcat();
        tomcat.setPort(port);
        tomcat.setBaseDir(baseDir.toString());
        tomcat.getConnector();   // Tomcat 10 起必须显式建 connector，否则不监听

        Context ctx = tomcat.addContext("", null);
        Wrapper wrapper = Tomcat.addServlet(ctx, "mcp", transport);
        // 必须开：Streamable HTTP 的 GET 是一条长活的 SSE 流，同步 servlet 会直接抛
        // IllegalStateException: 不支持异步
        wrapper.setAsyncSupported(true);

        // servlet 内部用 requestURI.endsWith(mcpEndpoint) 判断，两种映射都指向 /mcp
        ctx.addServletMappingDecoded(ENDPOINT, "mcp");
        ctx.addServletMappingDecoded(ENDPOINT + "/*", "mcp");

        buildHttp(transport);

        tomcat.start();
        System.err.println("[mcp] " + SERVER_NAME + " " + SERVER_VERSION
                + " ready on http://127.0.0.1:" + port + ENDPOINT);
        tomcat.getServer().await();
    }

    // ---------------- stdio ----------------

    private static void runStdio() throws Exception {
        var mapper = McpJsonDefaults.getMapper();
        // stdin 被包一层：客户端（agent / Claude Desktop）被强杀时管道立即 EOF，
        // 这里必须自己退出，否则会变成孤儿进程常驻。IDEA 里反复 Debug/Stop 会攒一堆 java。
        var transport = new StdioServerTransportProvider(mapper, exitOnStdinEof(), System.out);

        buildStdio(transport);

        System.err.println("[mcp] " + SERVER_NAME + " " + SERVER_VERSION + " ready on stdio");
        Thread.currentThread().join();
    }

    // ---------------- 两种传输共用的 server 配置与工具 ----------------

    /**
     * 两种 transport 的 sync() 返回不同 specification 子类，链式方法返回的是父类型而不是自类型，
     * 抽不出泛型方法，所以各写一条链。工具定义本身是共用的（见 {@link #tools()}）。
     */
    private static McpSyncServer buildHttp(HttpServletStreamableServerTransportProvider transport) {
        return McpServer.sync(transport)
                .serverInfo(SERVER_NAME, SERVER_VERSION)
                .instructions(INSTRUCTIONS)
                .capabilities(capabilities())
                .tools(tools())
                .build();
    }

    private static McpSyncServer buildStdio(StdioServerTransportProvider transport) {
        return McpServer.sync(transport)
                .serverInfo(SERVER_NAME, SERVER_VERSION)
                .instructions(INSTRUCTIONS)
                .capabilities(capabilities())
                .tools(tools())
                .build();
    }

    private static McpSchema.ServerCapabilities capabilities() {
        return McpSchema.ServerCapabilities.builder().tools(false).build();
    }

    private static McpServerFeatures.SyncToolSpecification[] tools() {
        var echo = new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder()
                        .name("echo")
                        .description("把传入的文本原样返回。用于验证客户端与 server 的链路是否通。")
                        .inputSchema(Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "text", Map.of("type", "string", "description", "要回显的文本")),
                                "required", List.of("text")))
                        .build(),
                (exchange, req) -> McpSchema.CallToolResult.builder()
                        .addTextContent(String.valueOf(req.arguments().get("text")))
                        .build());

        var add = new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder()
                        .name("add")
                        .description("两个整数相加，返回和。用来验证带类型的参数传递。")
                        .inputSchema(Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "a", Map.of("type", "integer", "description", "第一个加数"),
                                        "b", Map.of("type", "integer", "description", "第二个加数")),
                                "required", List.of("a", "b")))
                        .build(),
                (exchange, req) -> {
                    Object a = req.arguments().get("a");
                    Object b = req.arguments().get("b");
                    if (!(a instanceof Number) || !(b instanceof Number)) {
                        // 注意：SDK 默认 validateToolInputs=true，非法参数在进入这里之前就被
                        // JSON Schema 拦掉并回 isError。这段只在显式关掉校验时才生效，留着当双保险。
                        return McpSchema.CallToolResult.builder()
                                .addTextContent("ERROR: a 和 b 必须是整数，收到 a=" + a + " b=" + b)
                                .isError(true)
                                .build();
                    }
                    long sum = ((Number) a).longValue() + ((Number) b).longValue();
                    return McpSchema.CallToolResult.builder()
                            .addTextContent(String.valueOf(sum))
                            .build();
                });

        var now = new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder()
                        .name("now")
                        .description("返回服务器当前本地时间。用来验证无参数工具的调用。")
                        .inputSchema(Map.of("type", "object", "properties", Map.of()))
                        .build(),
                (exchange, req) -> McpSchema.CallToolResult.builder()
                        .addTextContent(LocalDateTime.now()
                                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                        .build());

        return new McpServerFeatures.SyncToolSpecification[]{echo, add, now};
    }

    /**
     * 包一层 stdin，读到 EOF 就退出进程（只在 stdio 传输下用）。
     *
     * 为什么必须做：stdio server 的生命周期归客户端管，但客户端被强杀（IDEA 的 Stop 按钮、
     * taskkill、崩溃）时不会发任何信号，只有管道会关闭。不处理 EOF 的话，server 仍在
     * join() 上挂着，成为一个永远不退的孤儿 java 进程。
     *
     * 延迟 200ms 再退，是给最后一批在途响应留出写回 stdout 的时间。
     */
    private static InputStream exitOnStdinEof() {
        return new FilterInputStream(System.in) {
            private final AtomicBoolean closing = new AtomicBoolean(false);

            private void onEof() {
                if (closing.compareAndSet(false, true)) {
                    Thread t = new Thread(() -> {
                        try {
                            Thread.sleep(200);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        System.exit(0);
                    }, "stdin-eof-exit");
                    t.setDaemon(false);
                    t.start();
                }
            }

            @Override
            public int read() throws IOException {
                int r = super.read();
                if (r < 0) onEof();
                return r;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int r = super.read(b, off, len);
                if (r < 0) onEof();
                return r;
            }
        };
    }
}
