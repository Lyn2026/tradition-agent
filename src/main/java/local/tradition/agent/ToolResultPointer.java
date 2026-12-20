package local.tradition.agent;

import local.tradition.llm.ChatMessage;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * 工具结果指针化：把"已经消费过、且随时能重新拿到"的工具结果换成一段指针，
 * 正文留在原处（磁盘 / 可重查的服务），模型需要细节时重新调用工具取回。
 *
 * <p>为什么值得做：实测一次 read_file 返回 32000 字符 = 17479 tokens，
 * 占 40960 窗口的 42.7%，且此后每一轮都要重新发送。换成指针后约 30 tokens，
 * 而且没有任何信息损失——文件还在磁盘上，重读只要 1ms。
 *
 * <p>三条约束（缺一不可）：
 * <ol>
 *   <li><b>只处理可重取的工具</b>：read_file / list_dir。结果随时间变化的（如 mcp now）
 *       和有副作用的（run_shell）一律不动，否则模型重取会拿到和当时不一样的东西。</li>
 *   <li><b>最近 keepRecent 条保持完整</b>：同一轮里模型刚拿到的结果正要用来决策，
 *       不能当轮就抽走。</li>
 *   <li><b>指针文本必须确定性</b>：不含耗时、时间戳、轮次号。否则 token 序列每轮都变，
 *       前缀缓存永远命中不了，省下的窗口会十倍还给 prefill。</li>
 * </ol>
 */
public final class ToolResultPointer {

    /**
     * 该工具的结果能不能靠"再调一次"原样拿回来。
     *
     * <p>只有可重取的才允许指针化。run_shell / write_file / mcp 工具一律不行——
     * 重跑一条命令可能重复写文件、删目录、发请求，指针文案里那句"需要正文请重新调用"
     * 会直接把模型引向重复执行。
     */
    public static boolean retrievable(String name) {
        return name != null && RETRIEVABLE.contains(name);
    }

    /** 可重取且重取结果不变的工具。新增工具时只在这里加，不要按"输出大不大"来判断。 */
    private static final Set<String> RETRIEVABLE = Set.of("read_file", "list_dir");

    private static final int FIRST_LINE_MAX = 60;
    private static final int ARGS_MAX = 120;

    private ToolResultPointer() {
    }

    /**
     * 原地把可指针化的历史工具结果替换成指针。重复调用是幂等的——已换成指针的消息
     * 长度已经小于 minChars，不会再被处理。
     *
     * @param messages   完整上下文，会被原地修改
     * @param minChars   小于该字符数的结果不值得指针化（指针本身也要几十字符）
     * @param keepRecent 最近 N 条工具结果保持完整
     * @return 省下的字符数，0 表示本次无处理
     */
    public static int apply(List<ChatMessage> messages, int minChars, int keepRecent) {
        if (messages == null || messages.isEmpty()) return 0;

        int totalTools = 0;
        for (ChatMessage m : messages) {
            if ("tool".equals(m.role())) totalTools++;
        }
        int pointerizable = totalTools - Math.max(0, keepRecent);
        if (pointerizable <= 0) return 0;

        // tool 消息本身不带参数，靠 assistant 的 toolCalls 顺序配对拿到（和 Ollama 的语义一致）
        Deque<ChatMessage.ToolCall> pending = new ArrayDeque<>();
        int saved = 0;
        int order = 0;
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (m.hasToolCalls()) {
                pending.addAll(m.toolCalls());
                continue;
            }
            if (!"tool".equals(m.role())) continue;

            ChatMessage.ToolCall call = pending.poll();
            int seq = order++;
            if (seq >= pointerizable) continue;

            String name = call != null ? call.name() : m.toolName();
            if (name == null || !RETRIEVABLE.contains(name)) continue;

            String content = m.content();
            if (content == null || content.length() < minChars) continue;

            String pointer = pointer(name, call == null ? "" : call.argumentsJson(), content);
            if (pointer.length() >= content.length()) continue;

            messages.set(i, m.withContent(pointer));
            saved += content.length() - pointer.length();
        }
        return saved;
    }

    /**
     * 生成指针，逐字符由输入决定：工具名 + 参数 + 字符数 + 首行，不含任何随时间变化的内容。
     *
     * <p>public 是为了让 AgentRunner 在写记忆时复用同一段文案——记忆里只存指针，不存正文，
     * 否则记忆这个"唯一真相"会被一次 read_file 灌进 8000 字符。
     */
    public static String pointer(String name, String argsJson, String content) {
        String args = argsJson == null ? "" : argsJson;
        if (args.length() > ARGS_MAX) args = args.substring(0, ARGS_MAX) + "…";
        // 文案里不要承诺工具本身不支持的能力（比如 read_file 没有的关键字），模型会照着提示去调。
        // 也别说成"限制/截断"——实测模型会理解成"工具只返回了这么多"，然后放弃任务；
        // 要说清"文件是完整的，只是没放进对话"。
        return "[已执行 " + name + "(" + args + ")，返回 " + content.length() + " 字符。"
                + "为省上下文，正文已从对话中移除（原始内容完整，未丢失）。"
                + "｜首行：" + firstLine(content)
                + "｜需要正文时重新调用该工具即可]";
    }

    private static String firstLine(String content) {
        int end = content.indexOf('\n');
        String line = (end < 0 ? content : content.substring(0, end)).strip();
        if (line.length() > FIRST_LINE_MAX) line = line.substring(0, FIRST_LINE_MAX) + "…";
        return line;
    }
}
