# tradition-agent

基于 **Nanbeige4.3-3B**（Ollama 本地）的传统 Agent 骨架：**单 Agent + function calling 循环**，就是 OpenAI Agents SDK / Spring AI 那一套市场主流结构，没有任何多模态、多 Agent、工作流编排的花活。

Spring Boot 3.5.3 / JDK 21 / Maven。

## 1. 结构

```
src/main/java/local/tradition
├── TraditionAgentApplication.java   启动类
├── config/AgentProperties.java      agent.* 配置绑定
├── llm/                             模型接入层
│   ├── LlmClient.java               接口（换 vLLM / OpenAI 网关只改实现）
│   ├── OllamaLlmClient.java         Ollama /api/chat，think=false
│   ├── ChatMessage.java             system/user/assistant/tool 统一消息 + ToolCall
│   ├── ToolSpec.java                工具声明（JSON Schema）
│   ├── ChatResult.java              一次调用的产出（content / tool_calls / tokens）
│   └── LlmException.java
├── tool/                            工具层
│   ├── AgentTool.java               @AgentTool 声明工具
│   ├── ToolParam.java               @ToolParam 声明参数
│   └── ToolRegistry.java            扫描 bean → Schema；反射调用；异常转 ERROR 文本
├── tools/                           内置工具
│   ├── FileTools.java               list_dir / read_file / write_file（写限工作区，读放行技能目录）
│   ├── ShellTools.java              run_shell（临时 .ps1 + UTF-8 BOM + GBK 回退）
│   └── SystemTools.java             now / char_count
├── skill/                           技能层
│   ├── Skill.java                   name / description / triggers / body
│   ├── SkillRegistry.java           扫描 skills-root、解析 frontmatter、触发词匹配
│   └── SkillTools.java              list_skills / load_skill（含单会话去重）
├── mcp/                              MCP 客户端层
│   └── McpClientManager.java        HTTP/stdio 连 server → initialize → 远端工具挂进 ToolRegistry
├── agent/
│   ├── AgentRunner.java             ★ ReAct 主循环
│   └── AgentResult.java             回答 + 轨迹 TraceStep[]
├── memory/ConversationMemory.java   会话滑动窗口
└── web/
    ├── AgentController.java         /api/agent/*
    └── GlobalExceptionHandler.java  模型故障 → 502
```

## 2. 循环长什么样

```
messages = [system, ...历史, 本轮用户输入]
  ┌─→ 模型（带工具清单）
  │     ├─ 有 tool_calls → 逐个执行 → 结果作为 role=tool 回填 → 回到顶部
  │     └─ 无 tool_calls → 这就是最终回答，落记忆，返回 ANSWER
  └── 熔断：轮数 / 墙钟 / token 任一超限 → 强制收尾，finished=false
```

三个刻意的设计：

- **工具异常不当异常抛**，包成 `ERROR: ...` 文本回给模型，让它自己纠正参数重试（已实测有效，见第 7 节）。
- **记忆只存 user/assistant 文本**，不存 tool 轨迹。否则下一轮出现"孤立的 tool 消息"，Ollama 会直接报错。
- **熔断兜底文案不进记忆**，它是系统状态不是对话内容。

### 熔断（三重闸门）

| 配置 | 默认 | 作用 |
| --- | --- | --- |
| `agent.max-steps` | 8 | 轮数上限 |
| `agent.time-budget` | 2m | 墙钟预算，每轮调模型前检查 |
| `agent.token-budget` | 60000 | 累计 prompt+completion 预算 |

只限轮数挡不住两种情况：8 轮 × 每轮 30K prompt = 24 万 token 的雪崩；8 轮 × 每次工具 60s 超时 = 8 分钟的挂起。所以墙钟和 token 各加一道闸。

返回值里的 `finishReason` 说明这次怎么结束的：`ANSWER` / `MAX_STEPS` / `TIME_BUDGET` / `TOKEN_BUDGET`。熔断时 `answer` 不是一句干巴巴的"未完成"，而是带上**模型最后一轮输出 + 最近 3 条工具结果**，方便判断它卡在哪。

## 3. 跑起来

```powershell
# 1. 起 Ollama（没起的话）
ollama serve

# 2. 编译 + 启动（或直接 .\run.ps1）
mvn -DskipTests package
java -jar target\tradition-agent.jar
```

服务在 `http://127.0.0.1:8088`。

```powershell
# 看当前模型/工具/沙箱
Invoke-RestMethod http://127.0.0.1:8088/api/agent/info

# 跑一次任务
$body = @{ sessionId = "s1"; message = "列出工作区文件，写一个 hello.txt 内容为你好，再读回来确认" } | ConvertTo-Json
Invoke-RestMethod -Uri http://127.0.0.1:8088/api/agent/run -Method Post -Body $body -ContentType "application/json; charset=utf-8"
```

| 接口 | 说明 |
| --- | --- |
| `POST /api/agent/run` | `{sessionId, message}` → `{answer, finished, turns, steps[], tokens}` |
| `DELETE /api/agent/sessions/{id}` | 清空该会话记忆 |
| `GET /api/agent/tools` | 当前工具与 JSON Schema（排查"模型为什么不调工具"用） |
| `GET /api/agent/info` | 模型 / 端点 / 沙箱 / 工具名 |
| `POST /api/skill/reload` | 重扫 `skills/`，改完 SKILL.md 不重启即可生效 |
| `POST /api/agent/mcp/reload` | 重连所有 MCP server，server 重启后用它恢复会话 |
| `GET /api/skill/list` | 内存里实际加载的技能（名字 / 描述 / triggers / 正文字数 / 来源文件） |

> 运行时新增技能：建目录写 SKILL.md → `curl.exe -X POST http://127.0.0.1:8088/api/skill/reload` → 下一条消息即可用。
> PowerShell 里 `curl` 是 `Invoke-WebRequest` 的别名，必须写 `curl.exe`。

### 在 IDEA 里打断点调 agent

**现在要两套运行配置，server 必须先起。** 当前配置是 Streamable HTTP，agent 通过 `http://127.0.0.1:8107/mcp` 连一个独立服务，不再拉子进程。顺序错了 agent 只会降级到 8 个本地工具，不会报错——很容易误以为接上了。

1. **先起 MCP server。** 两种方式任选：

   ```powershell
   # 命令行
   cd mcp-server
   mvn -DskipTests package        # 改了 mcp-server 代码必须重打
   java -jar target\mcp-http-server.jar
   ```

   或在 IDEA 里为 `mcp-server` 模块建一个 Application 配置，main class `local.mcp.Server`，**什么都不用加**（默认就是 HTTP 8107）。这个配置不需要 Debug，Run 就行——你要断的是 agent。

   看到这行才算起来了：`[mcp] tradition-mcp 0.1.0 ready on http://127.0.0.1:8107/mcp`

2. **再 Debug agent。** IDEA 里选 `TraditionAgent (8088)`（`.run/TraditionAgent (8088).run.xml`）。等价于：

   ```
   -Dfile.encoding=UTF-8
   --server.port=8088
   ```

3. 起来后看这四行日志，齐了就是 MCP 挂上了：

   ```
   MCP server [demo] 已连接：3 个工具，耗时 290 ms
   外部工具已挂载：mcp_demo__echo [mcp:demo]
   外部工具已挂载：mcp_demo__add [mcp:demo]
   外部工具已挂载：mcp_demo__now [mcp:demo]
   ```

   或者 `GET /api/agent/info`，看 `tools` 是不是 11 个、`mcp[0].connected` 是否 true、`mcp[0].transport` 是否 `http`。

4. 断点建议打在这两处，能看清模型"决定调工具"和"拿到结果"的接缝：

   | 位置 | 看什么 |
   | --- | --- |
   | `AgentRunner` 循环里 `llm.chat(...)` 之后 | `r.hasToolCalls()`、`r.toolCalls()` 的名字和参数 JSON |
   | `ToolRegistry.invoke(...)` 入口 | `name` 是 `mcp_demo__add` 还是本地 `add`，分流走没走对 |

   断在主线程时 MCP 调用也会停住（同步调用同一线程），这是正常的，不是卡死。

5. **改了 `mcp-server` 的代码**：重打包 → 重启 server → 调一次 `POST /api/agent/mcp/reload`，agent 不用重启。不 reload 会报 `MCP session with server terminated`。

6. **端口别撞。** server 占 8107，agent 占 8088。server 端口被占时启动直接抛异常；agent 端口被占时表现为 `Failed to start bean 'webServerStartStop'`，而且 MCP client 已经把工具挂上又拆掉了，日志会有一对"已连接/已关闭"，别被误导。

> 想切回 stdio（agent 拉子进程、不用先起 server）就把 `application.yml` 里 `url` 换成注释掉的 `command` 那段。stdio 下 server 侧有 stdin EOF 自退出的保护，Stop 不会留孤儿，见 `mcp-server/README.md`「进程生命周期」。

## 4. 加一个工具

就是一个带注解的方法，放在任意 `@Component` 里，重启即生效，不用改注册表、不用改 Schema：

```java
@Component
public class MyTools {

    @AgentTool(name = "http_get", description = "抓取一个 URL 的文本内容，用于查线上资料")
    public String httpGet(@ToolParam("完整 URL，含 http(s)://") String url) {
        // 返回值直接回填给模型；抛异常会被 ToolRegistry 包成 ERROR 文本
        return "...";
    }
}
```

参数名取编译期 `-parameters`（pom 已开），类型自动映射到 JSON Schema：`String→string`、`int/long→integer`、`double→number`、`boolean→boolean`、`List→array`、枚举自动带 `enum`。

## 5. 接入技能（Skill）

技能 = **一个目录 + 一份 SKILL.md**，是只读知识包，不是可执行插件。

```
skills/
├── weekly-report/SKILL.md       ← frontmatter + 正文
└── code-review-cn/SKILL.md
```

```markdown
---
name: weekly-report
description: 写中文工作周报时使用，规定固定四段结构与字数上限
triggers: [周报, 工作汇报, weekly report]
---

# 周报写作规范
（正文：模型加载后必须遵守的规则）
```

### 渐进披露三层

| 层 | 何时进上下文 | 成本 |
| --- | --- | --- |
| 元数据（name + description） | 每次请求都进 system prompt | 每个技能约 40 token |
| 正文（body，上限 8000 字符） | `load_skill` 或触发词命中时才进 | 0 ~ 2K token |
| 素材（同目录其他文件） | 模型自己用 `read_file` 按需读 | 按需 |

### 双通道加载（可开关）

| 模式 | 配置 | 行为 | 定位 |
| --- | --- | --- | --- |
| `model`（**默认**） | `agent.skill-routing=model` | 不预加载，只把 name+description 放 system，由模型调 `load_skill`；用户 `@name` 可强制 | **通用做法**（Claude Skills 同构） |
| `auto`（可选旁路） | `agent.skill-routing=auto` | 额外启用 SKILL.md 里的 `triggers` 关键词预加载 | 弱模型兜底，本地适配层，**不是通用方案** |

`triggers` 字段在示例技能里是注释掉的状态，要用 `auto` 才需要放开。

实测（同一批任务，本机 3B）：

| 任务 | `auto` | `model`（纯自主） |
| --- | --- | --- |
| 写本周周报 | 2 轮 / 2788 tok | 4 轮，自主 `list_skills → load_skill` |
| 按代码评审规范评审 | 4 轮 / 6391 tok | 2 轮，直接 `load_skill` |
| "这段代码有什么问题"（模糊） | 不命中，也未加载 | 1 轮，未加载 |
| 自主加载成功率 | 关键词决定，稳定 | 6/7，**不稳定**（temp=1.0 采样波动） |

结论：3B **能**自主加载，但会漏、会发散（有一次加载后连跑 8 轮 14792 token 才收住）。所以 `auto` 是成本优化，不是能力必需；接强模型直接切 `model`。

### 怎么在 prompt 里指定技能

三种方式，优先级从高到低：

| 写法 | 例子 | 生效条件 | 可靠性 |
| --- | --- | --- | --- |
| 显式点名 | `@weekly-report 帮我总结这周…` 或 `/weekly-report …` | token 与技能 `name` **完全一致** | 一定生效，不看路由配置 |
| 触发词 | `帮我写本周周报…` | 命中 frontmatter 的 `triggers`，且 `skill-routing=auto` | 稳定，取决于关键词覆盖 |
| 不指定 | `帮我总结这周的工作` | 模型自己判断要不要 `load_skill` | 6/7，会漏 |

实测：

| 输入 | 结果 |
| --- | --- |
| `@weekly-report 帮我总结这周：…` | `skill=weekly-report[用户显式指定]`，3 轮 |
| `/code-review-cn 看下这段…` | `skill=code-review-cn[用户显式指定]`，3 轮 |
| `@weekly-reprot …`（拼错） | 静默忽略 → 模型自己 `list_skills → load_skill` 补位，4 轮 |

拼错名字不会报错、也不会打断任务，只是回落到模型自主判断。`@` 只在**完全等于已注册技能名**时才生效，所以邮箱、路径不会被误认。

### 接入一个新技能（5 步）

1. 建目录：`skills/<技能名>/SKILL.md`
2. 写 frontmatter：`name`（唯一，`@` 点名就靠它）、`description`（模型判断的唯一依据，写清"什么时候用"）、`triggers`（可选，仅 `auto` 用）
3. 写正文：只写**可执行、可验证**的规则（"全文不超 300 字"能验，"要专业"不能验）
4. 素材（模板/片段）放同目录，模型用 `read_file` 按需读
5. 重启服务生效，然后验证：跑一次请求，看返回 `steps` 里有没有 `kind=skill` 的条目或 `load_skill` 调用

**必写的一句**：正文末尾加「不要探索工作区、不要读文件、不要执行命令，直接按格式输出」。实测同一句周报需求：不加这句 8 轮 / 14792 token（模型自己跑 `run_shell`、`list_dir` 找不到东西），加上之后 2 轮 / 2708 token。

注意：技能不是工具，`GET /api/agent/tools` 里**看不到**它；要看清单用 `list_skills` 工具或 `skills/` 目录。

`triggers` 用词要对齐用户真实说法："代码评审"命中，"看看这段代码"不命中。这是关键词路由的固有代价，宁可多写几个同义词，也不要用泛词（"代码"会让所有写代码的需求都误命中）。

### 三个工程约束

- **去重**：技能正文进了 messages 会随每轮完整重发。同一 session 重复 `load_skill` 直接返回"已加载过，别重复调"，否则 token 翻倍。实测加这条之后，周报任务从 4 轮降到 2 轮。
- **上限**：单会话最多加载 3 个技能，单份正文截断到 8000 字符——32K 上下文塞不下更多。
- **沙箱**：`read_file` / `list_dir` 对技能目录放行（模型要能读同目录素材），**写操作仍然只允许工作区**。实测 `read_file` 读 `skills/weekly-report/SKILL.md` 成功，读 `C:/Windows/win.ini` 被 `SecurityException` 拒绝。

### 实测（本机 3B）

| 用例 | 触发方式 | 轮数 | tokens | 结果 |
| --- | --- | --- | --- | --- |
| 写本周周报 | `triggers` 命中 weekly-report | 2 | 2788 / 190 | 四段结构照做，缺数字时写"暂无量化数据"未编造 |
| 评审 Java 代码（无"代码评审"字样） | 未命中，模型也没主动加载 | 2 | — | 凭自己答，**技能完全没生效** |
| 同上，改为"按代码评审的规范…" | `triggers` 命中 code-review-cn | 4 | 6391 / 436 | 先结论后问题、按 BLOCKER/MAJOR/MINOR 排序，格式正确 |

第三行那 4 轮里，3 轮花在模型反复 `read_file` 找源码文件（没找到）——这是 3B 的探索行为，不是技能层的问题。

## 6. 接入 MCP server（作为客户端）

`McpClientManager` 在启动时连每个配置的 server，握手后把它的工具挂进 `ToolRegistry`。
**`AgentRunner` 完全不知道 MCP 的存在**——远端工具和本地工具在它眼里一模一样，都只是 `ToolSpec` + 一个能返回字符串的调用口。

支持两种传输，配置二选一，`url` 优先：

| 配置 | 传输 | 进程归属 |
| --- | --- | --- |
| `url: http://127.0.0.1:8107/mcp` | Streamable HTTP | **独立服务，agent 不管它**，必须先起 |
| `command` + `args`（末尾加 `stdio`） | stdio | agent 启动时拉成子进程，自己管 |

### 配置

```yaml
agent:
  mcp:
    enabled: true
    servers:
      - name: demo                      # 会进工具名，起短一点
        url: http://127.0.0.1:8107/mcp  # HTTP 就这样写
        timeout: 30s                    # 单次 tools/call 上限
```

切回 stdio 是把 `url` 换成：

```yaml
        command: java
        args: [-Dfile.encoding=UTF-8, -jar, D:/.../mcp-server/target/mcp-http-server.jar, stdio]
```

启动日志会明确告诉你结果：

```
外部工具已挂载：mcp_demo__echo [mcp:demo]（本地 8 + 外部 1）
外部工具已挂载：mcp_demo__add [mcp:demo]（本地 8 + 外部 2）
外部工具已挂载：mcp_demo__now [mcp:demo]（本地 8 + 外部 3）
MCP server [demo] 已连接：3 个工具，耗时 290 ms
```

`GET /api/agent/info` 的 `mcp` 字段能看到传输方式、端点、连接状态和挂上来的工具名：

```json
{"name":"demo","connected":true,"transport":"http","url":"http://127.0.0.1:8107/mcp",
 "command":null,"serverInfo":"tradition-mcp","tools":["mcp_demo__echo","mcp_demo__add","mcp_demo__now"]}
```

### server 重启后要 reload

Streamable HTTP 的会话状态在服务端，server 一重启 session 就没了，客户端再调会报
`MCP session with server terminated`，而且 SDK 不会自动重新握手。改完 server 代码不用重启 agent：

```powershell
curl.exe -X POST http://127.0.0.1:8088/api/agent/mcp/reload
```

这个接口先关旧 client、把旧工具从注册表摘掉，再重新连。连不上就降级到只有本地工具（8 个），不影 agent 启动。

实测闭环（2026-12-15）：

| 步骤 | `tools` 数量 | `mcp.connected` |
| --- | --- | --- |
| 初始 | 11 | true |
| 停掉 server → reload | 8 | false |
| 重新起 server → reload | 11 | true |
| 调 `mcp_demo__add` | 返回 42 | — |

### 工具命名

`mcp_<server>__<tool>`。双下划线分隔 server 和工具，避免 server 名里带下划线时歧义。

前缀解决的是**名字冲突**（不会覆盖本地工具），但解决不了**语义冲突**——见下面第 4 个坑。

### trace 里区分本地 / MCP

`steps[]` 的每个 tool 步骤多一个 `source` 字段，`kind` 保持不变：

```json
{"step":1,"kind":"tool","name":"mcp_demo__add","source":"mcp:demo","output":"393","latencyMs":77}
{"step":1,"kind":"tool","name":"char_count","source":"local","output":"字符数=4，行数=1","latencyMs":7}
```

取值就三种：`local`（本地 `@AgentTool`）、`mcp:<serverName>`（跨进程）、`null`（`kind` 是 model / skill，不适用）。

**为什么不直接把 `kind` 写成 `mcp`**：`AgentRunner.close()` 的熔断兜底靠 `"tool".equals(s.kind())` 筛最近 3 条工具结果，改 `kind` 会让 MCP 调用从兜底文案里消失，故障时更看不出卡在哪。来源是工具调用的属性，不是步骤类型，所以单开一个字段；旧的三处 `TraceStep` 构造走 6 参重载，`source` 自动为 null。

日志同一行也带上了：`[turn 1] mcp_demo__add [mcp:demo] -> 77ms`。

### 实测（2026-12-15，HTTP 模式）

| 用户输入 | 模型选择 | 耗时 | 结果 |
| --- | --- | --- | --- |
| 用 mcp_demo__add 算 137 加 256 | `mcp_demo__add` | 38 ms | 返回 393 |
| 用 mcp_demo__now 查服务器时间 | `mcp_demo__now` | 4 ms | `2026-12-15 10:33:12` |
| 用 mcp_demo__echo 把「HTTP 跨进程」原样返回 | `mcp_demo__echo` | 3 ms | 中文往返无乱码 |
| 用 char_count 数「你好世界」 | `char_count`（本地） | 2 ms | 4 个字，本地工具未受影响 |
| 停掉 server 后再调 add | `mcp_demo__add` | — | `ERROR: ConnectException`，agent 不崩，模型自己解释原因 |
| server 重启后不 reload 直接调 | `mcp_demo__add` | — | `ERROR: MCP session with server terminated` |

stdio 模式下同样的 `add` 是 77 ms，HTTP 快一倍——省掉了写管道和对端进程调度。

### 三个坑

**1. Jackson 版本打架，会直接打挂整个应用。**

MCP SDK 默认带 `mcp-json-jackson3`（Jackson 3.1.4），它要 `jackson-annotations` 2.21 才有 `JsonSerializeAs`；Spring Boot 3.5.3 锁在 2.19.1。结果：

```
java.lang.NoClassDefFoundError: com/fasterxml/jackson/annotation/JsonSerializeAs
→ BeanCreationException: mcpClientManager → 应用启动失败
```

解法不是升级注解，而是**换掉 SDK 的 JSON 变体**（BOM 里自带 Jackson 2 版本）：

```xml
<dependency>
  <groupId>io.modelcontextprotocol.sdk</groupId>
  <artifactId>mcp</artifactId>
  <exclusions>
    <exclusion>
      <groupId>io.modelcontextprotocol.sdk</groupId>
      <artifactId>mcp-json-jackson3</artifactId>
    </exclusion>
  </exclusions>
</dependency>
<dependency>
  <groupId>io.modelcontextprotocol.sdk</groupId>
  <artifactId>mcp-json-jackson2</artifactId>
</dependency>
```

换完 `dependency:tree` 里 `tools.jackson` 全消失，与 Spring 的 Jackson 2.19.1 同源。

**2. `catch (Exception)` 兜不住 `NoClassDefFoundError`。**

坑 1 第一次出现时，`McpClientManager.start()` 里明明写了 try-catch，应用还是挂了——因为 `NoClassDefFoundError` 是 `Error` 不是 `Exception`。可选组件的初始化兜底必须 `catch (Throwable)`，否则"连不上就降级"这个设计根本不成立。

**3. 前缀防不住语义冲突。**

本地有 `now`，远端有 `mcp_demo__now`，描述几乎一样。问"现在几点了"，模型选了**本地**那个——名字短、先出现。写"用**服务器**现在几点"这种强提示也没用：实测一条消息里同时要加法和时间，加法走了 MCP，时间照样走本地。

要消除这种歧义，别指望前缀，得让描述本身可区分：远端工具的描述里写清"这是外部 MCP 服务提供的时间"，或者干脆别在两个地方提供同一能力。

**4. Streamable HTTP 的 session 活不过 server 重启。**

握手后服务端给一个 `Mcp-Session-Id`，后续请求都带它。server 一重启 session 表清空，客户端报 `MCP session with server terminated`，SDK 不会自动重新 `initialize`。

这是 HTTP 模式相比 stdio 多出来的运维负担：stdio 下 server 死了 agent 会自己重开子进程，HTTP 下必须显式重连。已经给了 `POST /api/agent/mcp/reload`，改完 server 代码不用重启 agent。

### 加第二个 server

往 `servers` 里再加一条即可，多个 server 的工具名靠 `<server>` 段天然隔离。单个 server 连不上只记 WARN，不影响其他 server 和本地工具。

混合接法也是允许的：一个走 HTTP、一个走 stdio，`McpClientManager` 按条目各自判断。

## 7. 实测记录（本机 RTX 4060 Laptop / nanbeige-agent 2.6 GB）

| 场景 | 结果 |
| --- | --- |
| 多工具链（list_dir → write_file → read_file） | 4 轮，10.0 s，prompt 4021 / completion 182 tokens，落盘内容与读回一致 |
| 同 session 第二轮追问"我刚才写了什么" | 命中记忆，答案准确（未调工具） |
| run_shell 首次调用 | 模型生成非法 PowerShell，工具返回可读中文错误 → 下一轮自行改对，`exit=0` |
| 双工具任务，默认预算 | `ANSWER`，2 轮，2.8 s |
| 双工具任务，`max-steps=1` | `MAX_STEPS`，1 轮，兜底文案含 list_dir 结果 |
| 双工具任务，`time-budget=500ms` | `TIME_BUDGET`，1 轮，兜底文案含 2 条工具结果 |
| 双工具任务，`token-budget=100` | `TOKEN_BUDGET`，1 轮（累计 884 prompt tokens 已超） |

`run_shell` 踩过的两个坑已经固化在实现里：

1. **不能把带中文的命令直接拼进 `powershell.exe -Command`**：JDK 在 Windows 上按本地 ANSI 代码页拼命令行，中文变乱码，报 `Invalid parameter - <乱码>`。改为写临时 `.ps1` 用 `-File` 执行。
2. **`.ps1` 必须 UTF-8 带 BOM**：否则 Windows PowerShell 5.1 按 ANSI 读，中文乱码；语法错误是在脚本执行前抛的，那批 stderr 仍是 GBK，所以要"UTF-8 严格解码失败 → 回退 GBK"。

## 8. 还没做的（骨架边界）

- 流式输出（SSE + Ollama NDJSON 增量解析）
- 工具并行执行、单工具级超时/重试
- 记忆持久化（现在是进程内 `ConcurrentHashMap`，重启即清）
- 鉴权、限流、多租户 session 隔离
- 结构化输出 / JSON mode

这些都不影响现在这套分层：换实现不动调用方。
