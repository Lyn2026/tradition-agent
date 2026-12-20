# mcp-http-server

一个最小的 MCP server：Java 21 + 官方 SDK `io.modelcontextprotocol.sdk:mcp` 2.0.1。
默认走 **Streamable HTTP**，同一套工具也能切回 stdio。只有三个工具，用来验证链路和当模板往上加。

```powershell
java -jar target\mcp-http-server.jar          # Streamable HTTP，默认 8107
java -jar target\mcp-http-server.jar 9000     # 换端口
java -jar target\mcp-http-server.jar stdio    # stdio，客户端用管道拉起本进程
```

## 跑起来

```powershell
# 打包（产物 target/mcp-http-server.jar，9.4 MB，含依赖 + 嵌入式 Tomcat）
mvn -q -DskipTests package

# HTTP 模式：直接起，确认监听
java -jar target\mcp-http-server.jar
```

启动成功会打一行（stderr）：

```
[mcp] tradition-mcp 0.1.0 ready on http://127.0.0.1:8107/mcp
```

手工握手验证（关键是 `Accept` 头必须同时接受两种类型）：

```powershell
$body = '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"probe","version":"1"}}}'
Invoke-WebRequest -Uri "http://127.0.0.1:8107/mcp" -Method Post -Body $body `
  -ContentType "application/json" `
  -Headers @{ Accept = "application/json, text/event-stream" }
```

实测（2026-12-15）：

```
status=200
Mcp-Session-Id: a5a5b1d3-bbff-406e-b950-fb989c7cbb07
body: {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{...},
       "serverInfo":{"name":"tradition-mcp","version":"0.1.0"},"instructions":"..."}}
```

冒烟测试（走 stdio，仍然是 6 项断言）：

```powershell
python test_client.py
```

```
[1 initialize]  serverInfo=tradition-mcp 0.1.0  protocolVersion=2025-06-18   PASS
[2 tools/list]  echo, add, now                                              PASS
[3 echo 中文]   "你好，MCP！" 原样返回，未乱码                                PASS
[4 add 3+4]     7                                                          PASS
[5 非法参数]    isError=true + "已找到 string，必须是 integer"                PASS
[6 now]         2026-12-15 10:01:54                                        PASS
结果: 6 通过, 0 失败
```

## 目录

```
mcp-server/
├── pom.xml                       mcp-bom 2.0.1 + mcp + tomcat-embed-core，shade 打成 fat jar
├── src/main/java/local/mcp/
│   └── Server.java               两种传输 + 三个工具，约 230 行
├── test_client.py                stdio 协议冒烟测试（Windows 上 pipe 不能用 select，用读线程+队列）
└── README.md
```

## 三个工具

| 工具 | 参数 | 用途 |
|---|---|---|
| `echo` | `text: string` | 验证链路通不通，中文编码对不对 |
| `add` | `a: integer, b: integer` | 验证带类型的参数传递 |
| `now` | 无 | 验证无参数工具 |

## 接到客户端

### 自己的 agent（本项目）

`application.yml` 里给 `url` 就是 HTTP，给 `command` 就是 stdio：

```yaml
agent:
  mcp:
    servers:
      - name: demo
        url: http://127.0.0.1:8107/mcp   # ← HTTP
        timeout: 30s
```

`url` 优先于 `command`。两者都没配的条目会被跳过并打 warn。

客户端实现见 `../src/main/java/local/tradition/mcp/McpClientManager.java`：

```java
var transport = HttpClientStreamableHttpTransport.builder(server.url())
        .jsonMapper(McpJsonDefaults.getMapper())
        .connectTimeout(server.timeout())
        .build();
```

### MCP Inspector（官方调试器，带界面）

```powershell
npx -y @modelcontextprotocol/inspector
```

打开界面后 Transport 选 `Streamable HTTP`，URL 填 `http://127.0.0.1:8107/mcp`，点 Connect → List Tools。

### Claude Desktop / 其他客户端

新版客户端支持在 `claude_desktop_config.json` 里直接写 `url`：

```json
{
  "mcpServers": {
    "tradition-mcp": {
      "url": "http://127.0.0.1:8107/mcp"
    }
  }
}
```

不想用 HTTP 的客户端仍可走 stdio（配置 `command` + `args`，末尾加 `stdio`）：

```json
{
  "mcpServers": {
    "tradition-mcp": {
      "command": "java",
      "args": ["-Dfile.encoding=UTF-8", "-jar",
               "D:\\nanbeige-model\\agents\\traditionagent\\mcp-server\\target\\mcp-http-server.jar",
               "stdio"]
    }
  }
}
```

## Streamable HTTP 的四条约束

**1. server 侧实现是 servlet，必须开 async。**

`HttpServletStreamableServerTransportProvider` 是个 `jakarta.servlet.http.HttpServlet`，GET 请求是一条长活的 SSE 流。不设 `wrapper.setAsyncSupported(true)`，第一次 GET 就抛不支持异步。

**2. 必须有个 servlet 容器。**

用嵌入式 Tomcat 10.1（`tomcat-embed-core`），不引 Spring——server 越薄，越能说明 MCP server 用什么技术栈都行。Tomcat 10.1 = jakarta.servlet 6.0，和 SDK 编译时的命名空间一致。

**3. session 在服务端，重启即失效。**

握手成功后响应头带 `Mcp-Session-Id`，之后每个请求都要带它。server 一重启，session 表清空，客户端再调直接报：

```
MCP 工具 add 调用失败：RuntimeException: MCP session with server terminated
```

SDK **不会**自动重新 `initialize`。所以改 server 代码后的流程是：重打包 → 重启 server → 让客户端重连。本项目给了个不用重启 agent 的入口：

```powershell
curl.exe -X POST http://127.0.0.1:8088/api/agent/mcp/reload
```

**4. 端口冲突会把整个应用打挂。**

`tomcat.setPort(8107)` 被占用时启动直接抛异常。stdio 模式不存在这个问题（管道不占端口），换成 HTTP 后要习惯先看端口。

## stdio 模式（保留，用于对照）

`java -jar mcp-http-server.jar stdio`。三条铁律仍然成立：

**1. stdout 只能有协议消息。**
任何 `System.out.println`、日志框架默认输出落进 stdout，客户端会在那一行解析失败并断开。本项目所有日志走 `System.err`，`slf4j-simple` 默认也是 stderr。

**2. stdout / stderr 必须 UTF-8。**
Windows 下 JVM 默认跟随控制台代码页（GBK），中文一律乱码。`Server.java` 开头就 `setOut` / `setErr` 成 UTF-8，**必须在构造 transport 之前**——transport 构造时就把 `System.out` 捕获了。

实测过不修的后果：SDK 的校验错误 `已找到 string，必须是 integer` 会变成 `���ҵ� string�������� integer`。

**3. 主线程必须挂住。**
`McpServer.sync(...).build()` 之后，transport 的工作线程是 daemon，`main` 一返回进程就退。所以 stdio 分支最后是 `Thread.currentThread().join()`。

### 进程生命周期（仅 stdio）

**stdin 读到 EOF，进程自己退出。** `Server.java` 把 `System.in` 包了一层 `FilterInputStream`，`read` 返回 -1 时起一个 200ms 后 `System.exit(0)` 的线程，然后把包装流交给 transport。

为什么不能指望客户端 kill：客户端被强杀时（IDEA 的 Stop 按钮、`taskkill /F`、崩溃）不会发任何信号，也不会跑 shutdown hook，只有管道会关闭。不处理 EOF，`main` 就一直挂在 `join()` 上，变成永远不退的孤儿 java 进程——IDEA 里反复 Debug/Stop 会攒一堆。

实测（强杀 agent 父进程 → 子进程）：

| 版本 | 强杀父进程 3~4 秒后 |
|---|---|
| 不处理 EOF | 子进程存活，`Win32_Process` 里父 PID 已不存在（孤儿） |
| 处理 EOF（当前） | 子进程已退出，无残留 |

HTTP 模式不涉及这段：没有子进程，也就没有孤儿。

## 两种传输的实测对比

| 指标 | stdio | Streamable HTTP |
|---|---|---|
| 产物大小 | 5.94 MB | 9.4 MB（+嵌入式 Tomcat） |
| 客户端连接耗时 | 794 ms（含起 JVM） | **290 ms** |
| `add` 调用 | 77 ms | **38 ms** |
| `now` 调用 | — | 4 ms |
| 进程管理 | agent 拉子进程，要防孤儿 | 独立服务，无需管理 |
| 跨机器 | 不行 | 可以 |
| server 重启后 | 杀掉重拉即可 | session 失效，需 reload |

## 加一个工具

三步，改 `Server.java` 的 `tools()`：

```java
var myTool = new McpServerFeatures.SyncToolSpecification(
    McpSchema.Tool.builder()
        .name("my_tool")
        .description("模型靠这句话判断该不该调你，写具体点")
        .inputSchema(Map.of(
            "type", "object",
            "properties", Map.of("x", Map.of("type", "string")),
            "required", List.of("x")))
        .build(),
    (exchange, req) -> McpSchema.CallToolResult.builder()
        .addTextContent("结果：" + req.arguments().get("x"))
        .build());
```

然后把 `myTool` 加进 `tools()` 返回的数组。

两种传输共用这一份定义：`buildHttp()` 和 `buildStdio()` 各自往自己的 server 上挂同一个数组。
（写不出泛型辅助方法：两种 transport 的 `sync()` 返回不同 specification 子类，链式方法返回的是父类型而不是自类型。）

## 两个已经确认的行为

**参数校验在 handler 之前。**
SDK 默认 `validateToolInputs=true`。参数不合法时，handler 根本不会被调用，SDK 直接返回 `isError: true` + JSON Schema 的错误说明。所以 `add` 里那段手工类型检查是死代码，只在显式 `.validateToolInputs(false)` 时才有用，留着当双保险。

**能力声明会带 logging。**
`capabilities` 里只设了 `tools(false)`，但响应中出现了 `"logging":{}`，是 SDK 自己补的。不影响客户端，不用管。

## 版本

- SDK：`io.modelcontextprotocol.sdk:mcp` 2.0.1（BOM 管理版本）
- 容器：`tomcat-embed-core` 10.1.39（仅 HTTP 模式的 server 侧需要）
- 协议版本：`2025-06-18`（带 initialize 握手、带 session）
- 另有 modern server（`io.modelcontextprotocol.modern.*`，2026-07-28 规范、无握手、无 session）需要 SDK 2.2.0+，目前客户端支持面小，未采用
