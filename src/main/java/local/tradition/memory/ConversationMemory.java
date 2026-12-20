package local.tradition.memory;

import local.tradition.config.AgentProperties;
import local.tradition.llm.ChatMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话记忆：分四层，而不是"最近 N 条消息"一条队列。
 *
 * <pre>
 * ① 锚点    第 1 条 user（任务目标）                 永不淘汰
 * ② 摘要    已完成 / 关键事实 / 失败尝试 / 产物       滚动更新，规则生成
 * ③ 原文    最近若干轮完整轨迹                       按字符预算淘汰
 * ④ 指针    tool 消息进记忆时只存指针                 随 ③ 一起滚动
 * </pre>
 *
 * <p>为什么不再用"条数窗口"：16 条消息可以是 2400 tokens，也可以是 22000 tokens，
 * 全看用户贴了多长的内容；而且 FIFO 会把第 1 轮说的任务前提当垃圾丢掉，
 * 模型到第 9 轮开始用错的技术栈——那是"留错东西"，不是"变太大"。
 *
 * <p>为什么按"轮"折叠：一条 tool 消息必须跟它前面那条带 tool_calls 的 assistant 同生共死。
 * 单独删掉任何一边，下一轮重建出来的 messages 就有孤立的 tool 消息，多数端点直接报错。
 *
 * <p>tool 结果进记忆时已经是指针（由 AgentRunner 压好），正文不进记忆——
 * 记忆是唯一真相，正文留在磁盘上随时能重读，不该占这份唯一副本。
 */
@Component
public class ConversationMemory {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final int maxChars;
    private final int anchorMaxChars;

    public ConversationMemory(AgentProperties props) {
        this.maxChars = props.memoryRecentMaxChars();
        this.anchorMaxChars = props.memoryAnchorMaxChars();
    }

    private static final class Session {
        final List<ChatMessage> anchors = new ArrayList<>(1);
        final List<ChatMessage> recent = new ArrayList<>();
        final SessionSummary summary = new SessionSummary();
        int chars = 0;
    }

    /**
     * 重建用的历史：锚点在前，最近原文在后。
     * 摘要不在这里——它由 {@link #summaryText} 单独拼进 system，避免以 user 身份获得指令级权限。
     */
    public List<ChatMessage> history(String sessionId) {
        Session s = sessions.get(sessionId);
        if (s == null) return List.of();
        synchronized (s) {
            List<ChatMessage> out = new ArrayList<>(s.anchors.size() + s.recent.size());
            out.addAll(s.anchors);
            out.addAll(s.recent);
            return out;
        }
    }

    /** 拼进 system 的压缩摘要。没有折叠过任何轮次时返回空串。 */
    public String summaryText(String sessionId) {
        Session s = sessions.get(sessionId);
        if (s == null) return "";
        synchronized (s) {
            return s.summary.render();
        }
    }

    /** 锚点层单独取：对外分层展示用，不要让调用方靠"是不是第 1 条"去猜。 */
    public List<ChatMessage> anchors(String sessionId) {
        Session s = sessions.get(sessionId);
        if (s == null) return List.of();
        synchronized (s) {
            return List.copyOf(s.anchors);
        }
    }

    /** 最近原文层单独取。指针也在这个层里，靠 content 前缀区分。 */
    public List<ChatMessage> recent(String sessionId) {
        Session s = sessions.get(sessionId);
        if (s == null) return List.of();
        synchronized (s) {
            return List.copyOf(s.recent);
        }
    }

    /** 当前最近原文层占用的字符数（就是决定要不要折叠的那个数）。 */
    public int recentChars(String sessionId) {
        Session s = sessions.get(sessionId);
        if (s == null) return 0;
        synchronized (s) {
            return s.chars;
        }
    }

    public void append(String sessionId, ChatMessage message) {
        if (message == null) return;
        Session s = sessions.computeIfAbsent(sessionId, k -> new Session());
        synchronized (s) {
            // 第 1 条 user 是任务目标，单独钉住，任何情况下都不参与淘汰
            if (s.anchors.isEmpty() && "user".equals(message.role())) {
                s.anchors.add(truncateAnchor(message));
                return;
            }
            s.recent.add(message);
            s.chars += weight(message);
            fold(s);
        }
    }

    /** 会话清零（换任务、重开会话时用）。 */
    public void reset(String sessionId) {
        sessions.remove(sessionId);
    }

    public int size(String sessionId) {
        Session s = sessions.get(sessionId);
        if (s == null) return 0;
        synchronized (s) {
            return s.anchors.size() + s.recent.size();
        }
    }

    // ---------------- 内部 ----------------

    /** 超预算就把最早的一整轮折叠进摘要，直到回到预算内或只剩一轮（正在进行的那轮不折）。 */
    private void fold(Session s) {
        while (s.chars > maxChars) {
            int end = firstTurnEnd(s.recent);
            if (end < 0) break;                       // 只剩一轮，没有可折叠的历史
            List<ChatMessage> turn = new ArrayList<>(s.recent.subList(0, end));
            s.recent.subList(0, end).clear();
            for (ChatMessage m : turn) s.chars -= weight(m);
            s.summary.absorb(turn);
        }
    }

    /**
     * 最近窗口里"第一轮"的结束位置（不含）。
     * recent 的第一条 user 之前那段属于锚点那一轮，所以从 0 开始算，
     * 遇到第二条 user 就是边界。返回 -1 表示不足两轮，不能折。
     */
    private int firstTurnEnd(List<ChatMessage> recent) {
        boolean seenUser = false;
        for (int i = 0; i < recent.size(); i++) {
            if (!"user".equals(recent.get(i).role())) continue;
            if (seenUser) return i;
            seenUser = true;
        }
        return -1;
    }

    /** 粗略字符权重：content + tool_calls 的 JSON。不需要精确，只需要单调可比。 */
    private static int weight(ChatMessage m) {
        int n = m.content() == null ? 0 : m.content().length();
        for (ChatMessage.ToolCall c : m.toolCalls()) {
            n += 20 + c.name().length() + c.argumentsJson().length();
        }
        return n;
    }

    private ChatMessage truncateAnchor(ChatMessage message) {
        String c = message.content();
        if (c == null || c.length() <= anchorMaxChars) return message;
        return message.withContent(c.substring(0, anchorMaxChars)
                + "\n…[任务目标已截断，原文 " + c.length() + " 字符]");
    }
}
