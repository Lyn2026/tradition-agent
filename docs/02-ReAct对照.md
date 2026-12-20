# 02 · 对照 ReAct，看清自己属于哪一类

> 用法：同 `01-运行链路.md`。`TODO` 填成真实内容，填不出来就回代码里查。
> 时间盒：精读 40 分钟 · 改造 2 小时 · 写笔记 40 分钟。

## 本周要交的三样

- [ ] 本文件填完（两部分：两个关键差异 + 三个问答）
- [ ] `docs/trace/` 下有一份真实 PPT 生成跑出来的 `trace.json`
- [ ] 能脱离文档，讲 3 分钟「ReAct 和我的实现差在哪」

---

## 一、ReAct 精读（40 分钟，只读这些）

论文：**ReAct: Synergizing Reasoning and Acting in Language Models**
arXiv `2210.03629`，Yao et al.，ICLR 2023。

**不要通读 10 页。** 只读四处，够写两个差异：

1. **Abstract** —— 5 分钟，抓一句话：它把 reasoning 和 acting 交织成什么
2. **Figure 1** —— 核心图，看懂 Thought / Action / Observation 三行长什么样
3. **Section 3 开头** —— 它怎么用 few-shot 示例教模型这个格式
4. **Table 1 附近** —— 它相对 CoT-only 和 Act-only 的提升在哪类任务

### 1.1 用你自己的话写 ReAct 的单轮格式

> 格式提醒：三段，不是两段。每段分别是什么角色的产物？

TODO

### 1.2 它的 Action 是怎么被代码识别的？

> 提示：**不是 JSON**。想一下模型输出 `Action: search[apple]` 这行纯文本，代码要做什么动作，才能分离出工具名 `search` 和参数 `apple`。
> 再想：模型写成 `Action: search (apple)` 会怎样。

TODO

---

## 二、两个关键差异（本周核心产出）

### 差异 1 · 动作的表达方式：文本协议 vs API 协议

| | ReAct                    | 本工程 |
|---|--------------------------|---|
| 模型怎么表达"我要调工具" | 模型会先思考缺少什么，抓住关键词，然后去调用工具 | 直接返回 `tool_calls` 结构化字段，`AgentRunner:217` 遍历 |
| 代码怎么拿到工具名和参数 | 不知道                      | `call.name()` / `call.argumentsJson()`（`AgentRunner:221`），后者已经是 JSON 字符串 |
| 格式不对会怎样 | 不知道                      | API 层校验，直接 400 |

一句话总结这一条：

TODO

### 差异 2 · Thought 段的存废

先看三处证据，再下结论：

1. `src/main/resources/prompts/system.txt` 第 7 条 —— 把原文抄在这里：

   你是运行在本地的通用任务 Agent，模型是 Nanbeige4.3-3B。

工作规则（最高优先级）：
1. 需要真实数据（文件内容、目录结构、命令输出、当前时间）时，必须调用工具获取，禁止凭空编造。
2. 一次只解决当前用户请求，不要替用户设想后续需求。
3. 工具失败时读取错误信息后自行修正参数重试；连续两次失败就如实说明失败原因。
4. 不要输出思考过程和分析步骤，直接给结论；回答用中文，简洁，不超过 200 字，除非用户要求展开。
5. 不确定的事实直说不知道，不要编造文件路径、命令结果或数据。
6. 所有文件操作都限制在给定的工作区根目录内，不要尝试访问工作区之外的路径。
7. 用户用 @技能名 或 /技能名 点名技能时，该技能规则已经附在系统提示里，必须严格遵守，不要再调用 load_skill 重复加载。


2. `application.yml:23` —— `think: false`

3. 你 12-16 打网关时，nemotron 的响应体里有一个 `reasoning` 字段

所以本工程对"思考"的态度，不是"没要求"，而是：

不显示思考的过程

**那思考去哪了？（这题决定你能不能答住追问三层）**

在大模型自己的缓存里面


> 提示：分了三种情况想——3B 本地、550B 网关、以及"思考根本没有发生"。

### 附·一个容易被漏掉的差异

一次能返回几个动作？

- ReAct：TODO
- 本工程：TODO（看 `AgentRunner:217` 的 `for` 循环，以及 `TraceStep` 为什么用 `"model"` 而不是 `"tool"` 标一次调用）

---

## 三、trace 改造（2 小时）

### 3.1 现状盘点

`AgentResult.TraceStep` 现在是 7 个字段（`AgentResult.java:37-45`）：

| 字段 | 是什么 | W2 要不要 |
|---|---|---|
| `step` | 第几轮 | 要（turn） |
| `kind` | model / tool / skill | 要 |
| `name` | 工具名 | 要（tool） |
| `input` | 入参，**截断 400 字符** | 要（args） |
| `output` | 出参，**截断 400 字符** | 要 |
| `latencyMs` | 耗时 | 要（ms） |
| `source` | local / mcp:demo | 要 |

W2 要求的 7 个字段缺 3 个；另外实测后**建议多记 1 个**（不在 PLAN 的 7 个里）：

| 要求字段 | 现状 | 差在哪 |
|---|---|---|
| `turn` | 有（`step`） | — |
| `tool` | 有（`name`） | — |
| `args` | 有（`input`，被截断） | 够用，但要接受"看到的不是全量" |
| `ms` | 有 | — |
| `outputChars` | **没有** | 只在日志 `AgentRunner:241` 打过，没进结构 |
| `promptTokens` | **没有（每轮）** | 只有 `AgentResult` 顶层的累计值 |
| `completionTokens` | **没有（每轮）** | 同上 |
| `reasoningTokens` ← 建议 | **没有** | 550B 的思考已被计费，但内容不进上下文 |

**为什么"每轮 token"必须补**：闸门 2 用的是累计 `usedTokens`，它只能告诉你"总共花了多少"。要看"第几轮开始逼近 40960"，必须看**单轮 prompt**。这正是 `peakPrompt` 那个 Map 存在的理由（`AgentRunner:188`），但它没进 trace。

**为什么还建议多记 `reasoningTokens`**（2026-12-19 实测，见下）：

550B 网关的响应体里，思考放在独立的 `message.reasoning` 字段，和 `content` 平级；`usage.completion_tokens_details.reasoning_tokens` 单独计量。实测 `13 * 17` 那道题：

| 项 | 值 | 说明 |
|---|---|---|
| `completion_tokens` | 95 | 计费总量 |
| `reasoning_tokens` | 28 | 其中 29% 花在思考上 |
| `content` | 正常答案 | 但这个模型**还在正文里又写了一遍"心算过程"** |

两个后果：

1. **成本不可见**：`OpenAiCompatibleLlmClient:168` 只读 `content`，`reasoning` 一个字符不取，`ChatResult` 也没地方放。于是那 28 个 token **算进了账单，但没有任何产物**。只看 `completionTokens`，你不知道其中多少是"看不见的思考"。
2. **prompt 约束不能撤**：模型有 `reasoning` 字段，不代表 `content` 干净——它照样会把推理写进正文。所以 `system.txt` 第 4 条对 550B 仍然必要，否则那些"先想一下"会直接进 PPT 文字。

### 3.2 要改的三处（增量，别重写）

**改 1：`TraceStep` 尾部加字段（必填 3 + 建议 1）**

```java
public record TraceStep(
        int step, String kind, String name,
        String input, String output, long latencyMs, String source,
        int outputChars, int promptTokens, int completionTokens,
        int reasoningTokens)   // 新增
```

现有的 6 参 / 7 参两个重载保留，转调新构造，补 `0` 即可 —— 这样 `PptToolsTest` / `ConversationMemoryTest` 的 28 个用例不会被迫改。

**改 2：三处构造调用各自补数**

| 位置 | 补什么 |
|---|---|
| `AgentRunner:152`（skill） | `s.body().length(), 0, 0, 0` |
| `AgentRunner:198`（model） | `0, r.promptTokens(), r.completionTokens(), r.reasoningTokens()` |
| `AgentRunner:237`（tool） | `output.length(), 0, 0, 0` |

**改 2b：`reasoningTokens` 会跨 4 个文件，先把链走通**

`TraceStep` 拿不到这个数，它只能来自 `ChatResult`，而 `ChatResult` 现在也没有。链路是：

```
网关响应 usage.completion_tokens_details.reasoning_tokens
  → OpenAiCompatibleLlmClient:168 附近读出来（缺省 0）
  → ChatResult 加 reasoningTokens 字段
  → AgentRunner:198 透传进 TraceStep
```

`OllamaLlmClient` 固定填 `0`（Ollama 不计量思考，且你 `think: false` 本来就没生成）。两个 client 都要改签名，改完 `ChatResult` 的构造点会全红，跟着补。

**怎么判读**：`reasoningTokens / completionTokens` 就是"思考占比"。这个比例高的任务，说明模型在纠结——正好是 W11 做 badcase 归因时要看的信号。

**改 3：落盘成 JSON，而不是日志**

入口只有一个：`AgentRunner.run()` 返回前。两个出口都要覆盖 —— `ANSWER`（`207`）和 `close()`（`293`）。

```java
// 伪代码，别照抄
Path dir = Path.of(props.workspaceRoot()).getParent().resolve("docs/trace");
Files.createDirectories(dir);
String name = "trace-" + LocalDateTime.now().format(...) + ".json";
objectMapper.writerWithDefaultPrettyPrinter().writeValue(file, result);
```

Spring Boot 已带 Jackson，注入一个 `ObjectMapper` 就行，不用加依赖。

### 3.3 验收标准

- [ ] 一次真实 PPT 生成跑完，`docs/trace/` 下多出一个 json
- [ ] 每个 step 的 7 个字段都有值，`promptTokens` 不是全 0
- [ ] 打开 json 能直接回答："第几轮 prompt 超过 3 万 token"
- [ ] 换 `--agent.provider=openai` 跑一次，`reasoningTokens` 不是全 0；切回 `ollama` 时它是 0 且不误报
- [ ] 能算出这次任务的**思考占比**（`reasoningTokens / completionTokens`），并指出它在哪一轮最高
- [ ] `mvn test` 仍然 28 个用例全绿
- [ ] 用 `--agent.ppt-mode=model` 和 `tool` 各跑一次，两份 trace 能并排对比

### 3.4 为什么不能落在 `target/`

mvn clean会删除掉target下面的文件重新编译， 如果放在target下面也会被删除

> 提示：想想 `mvn clean` 会做什么，以及这个文件你要不要交到 git 里。

---

## 四、必须自己回答的三个问题

### Q1 · 没有 Thought 段，会不会丢信息？丢在哪、为什么可以接受？

我的回答：

、不会丢， 重要的结果都在content里面

> 提示：分两半答。"算出来的那部分"丢没丢，和"看得见的那部分"丢没丢，答案不一样。
> 第二半的答案，正好是第三节 trace 改造存在的理由。

### Q2 · 为什么现在多数工程选 function calling 而不是 ReAct？

我的回答：
function calling 容易解析， 它有强制约束的 json schema,而react则需要解析字符串
function calling 失败会报400错误，而ract是静默失败，
function calling 每次只能返回多个calltool 属于并行， 而 react每次返回一个action
TODO

> 提示：从三个角度想——解析成本、失败模式、并行能力。

### Q3 · 显式 CoT 在什么场景还有价值？

我的回答：
推理过程是交付物
一些场景需要大量计算和推理， 显示推理过程能方便验算
非生产环境，便于调试

TODO

> 提示：反过来问——什么任务里，"先写一段推理"的收益大于它占的 token 和带来的格式风险？
> 你手里的 3B 和 550B 是两个相反的例子，都能用上。

---

## 五、我讲不清的地方

> 这栏是下周的起点，别留空。空着就说明这周没真读。

TODO ### Q1 · 没有 Thought 段，会不会丢信息？丢在哪、为什么可以接受？

---

## 六、周五复盘（照 PLAN 附录 B）

```
## W2 复盘
本周改造：
数据对比：
讲不清的地方：
下周第一步：
```
