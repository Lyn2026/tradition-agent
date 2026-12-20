package local.tradition.memory;

import local.tradition.llm.ChatMessage;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 会话的结构化摘要：把"已经被挤出最近窗口的轮次"压成固定字段。
 *
 * <p>两个刻意的选择：
 * <ol>
 *   <li><b>固定字段，不让自由发挥</b>——字段固定，压缩时就不会整类信息整体消失。
 *       自由摘要最容易漏掉的恰恰是"失败尝试"这类看起来没价值、但能防止重蹈覆辙的信息。</li>
 *   <li><b>规则抽取，不调 LLM</b>——实测本地 4.2B prefill 只有 813 tokens/s，
 *       摘 17479 tokens 要 21.5 秒；而且 temperature=1.0 会让同一段历史两次摘出不同文本，
 *       token 序列每轮都变，前缀缓存永远命中不了。规则抽取是 0 成本且逐字符确定的。</li>
 * </ol>
 */
public class SessionSummary {

    private static final int MAX_DONE = 5;
    private static final int MAX_ASKS = 4;
    private static final int MAX_FACTS = 8;
    private static final int MAX_FAILURES = 4;
    private static final int MAX_ARTIFACTS = 5;
    private static final int LINE_MAX = 70;
    private static final int RENDER_MAX = 1500;

    private static final Set<String> RETRIEVABLE = Set.of("read_file", "list_dir");
    private static final Pattern PATH_ARG = Pattern.compile("\"path\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern CMD_ARG = Pattern.compile("\"command\"\\s*:\\s*\"([^\"]+)\"");
    /** 指针文案形如：[已执行 read_file(...)，返回 1922 字符，正文已移出上下文｜…] */
    private static final Pattern PTR_CHARS = Pattern.compile("返回 (\\d+) 字符");

    private final Set<String> asks = new LinkedHashSet<>();
    private final Set<String> done = new LinkedHashSet<>();
    private final Set<String> facts = new LinkedHashSet<>();
    private final Set<String> failures = new LinkedHashSet<>();
    private final Set<String> artifacts = new LinkedHashSet<>();
    private int foldedTurns = 0;

    /** 把一整轮（从一条 user 到下一条 user 之前）折叠进来。调用方保证不会拆散 tool 配对。 */
    public void absorb(List<ChatMessage> turn) {
        if (turn == null || turn.isEmpty()) return;
        foldedTurns++;

        List<ChatMessage.ToolCall> pending = new ArrayList<>();
        for (ChatMessage m : turn) {
            if (m.hasToolCalls()) {
                pending.addAll(m.toolCalls());
                continue;
            }
            if ("tool".equals(m.role())) {
                ChatMessage.ToolCall call = pending.isEmpty() ? null : pending.remove(0);
                absorbTool(call != null ? call.name() : m.toolName(),
                        call != null ? call.argumentsJson() : "", m.content());
                continue;
            }
            if ("user".equals(m.role())) {
                // 用户问题必须留：规则摘要抽不出语义，只能保留开头，
                // 但"问过什么"这一栏决定了下一轮还知不知道对话的主线。
                addCapped(asks, firstLine(m.content()), MAX_ASKS);
                continue;
            }
            if ("assistant".equals(m.role()) && m.content() != null && !m.content().isBlank()) {
                addCapped(done, firstLine(m.content()), MAX_DONE);
            }
        }
    }

    private void absorbTool(String name, String args, String content) {
        if (name == null) return;
        String out = content == null ? "" : content;
        // 失败第一优先：它决定"下一轮别再这么试"
        if (out.startsWith("ERROR")) {
            addCapped(failures, name + "(" + shortArg(args) + ") → " + firstLine(out), MAX_FAILURES);
            return;
        }
        if ("write_file".equals(name)) {
            addCapped(artifacts, pathOf(args), MAX_ARTIFACTS);
            return;
        }
        if ("run_shell".equals(name)) {
            // 带上输出体量：模型据此判断该不该把结果落盘，而不是凭感觉重跑
            addCapped(facts, "执行 " + shortArg(args) + "（输出约 " + realChars(out) + " 字符）", MAX_FACTS);
            return;
        }
        if (RETRIEVABLE.contains(name)) {
            addCapped(facts, shortArg(args) + "（已读 " + realChars(out) + " 字符）", MAX_FACTS);
        }
    }

    /**
     * 记忆里的工具结果可能已经被指针化，此时 content 是指针文案，
     * 它的长度（约 94 字符）不代表真实输出量。必须从指针里取回原始字符数，
     * 否则摘要会把 1922 字符的文件记成"已读 94 字符"，模型据此误判文件很小。
     */
    private static int realChars(String out) {
        java.util.regex.Matcher m = PTR_CHARS.matcher(out);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                // 落回下面的长度兜底
            }
        }
        return out.length();
    }

    /** 渲染成一段可拼进 system 的文本。空会话返回空串。 */
    public String render() {
        if (foldedTurns == 0) return "";
        StringBuilder sb = new StringBuilder("【更早的 ").append(foldedTurns).append(" 轮已压缩】");
        appendBlock(sb, "用户问过", asks);
        appendBlock(sb, "已完成", done);
        appendBlock(sb, "关键事实", facts);
        appendBlock(sb, "失败尝试（不要重复同样的调用）", failures);
        appendBlock(sb, "产物", artifacts);
        String text = sb.toString();
        return text.length() > RENDER_MAX ? text.substring(0, RENDER_MAX) + "…" : text;
    }

    private void appendBlock(StringBuilder sb, String title, Set<String> items) {
        if (items.isEmpty()) return;
        sb.append('\n').append(title).append("：");
        for (String s : items) sb.append("\n- ").append(s);
    }

    private void addCapped(Set<String> target, String value, int cap) {
        if (value == null || value.isBlank()) return;
        target.add(value.strip());
        while (target.size() > cap) {
            String oldest = target.iterator().next();
            target.remove(oldest);
        }
    }

    private static String pathOf(String args) {
        Matcher m = PATH_ARG.matcher(args == null ? "" : args);
        return m.find() ? m.group(1) : shortArg(args);
    }

    private static String shortArg(String args) {
        String s = args == null ? "" : args.strip();
        Matcher m = CMD_ARG.matcher(s);
        if (m.find()) s = m.group(1);
        if (s.length() > LINE_MAX) s = s.substring(0, LINE_MAX) + "…";
        return s;
    }

    private static String firstLine(String text) {
        int nl = text.indexOf('\n');
        String line = (nl < 0 ? text : text.substring(0, nl)).strip();
        if (line.length() > LINE_MAX) line = line.substring(0, LINE_MAX) + "…";
        return line;
    }
}
