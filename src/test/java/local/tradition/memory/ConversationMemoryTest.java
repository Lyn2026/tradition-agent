package local.tradition.memory;

import local.tradition.config.AgentProperties;
import local.tradition.llm.ChatMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 四层记忆的结构不变量。不起 Spring、不连模型、不占端口，全套毫秒级。
 *
 * <p>这里锁的是"结构对不对"：锚点在不在、折叠会不会拆散 tool 配对、预算兜不兜得住。
 * 模型表现（记不记得住代号）是另一回事，只能端到端测，见下面的手工清单。
 */
class ConversationMemoryTest {

    /** 只关心两个预算，其余取配置文件同款默认值。 */
    private static AgentProperties props(int recentChars, int anchorChars) {
        return new AgentProperties(
                "http://127.0.0.1:11434", "nanbeige-agent", 1.0, false, 40960, 8,
                Duration.ofMinutes(5), 60_000, Duration.ofMinutes(5), 16,
                "workspace", "skills", "model", "classpath:prompts/system.txt",
                1200, 1, recentChars, anchorChars, "output", 8000,
                // 模板相关：本测试不关心，留空 = 走内置版式
                "", 0, 0, "", 0,
                // PPT 路线：默认 tool；模型接入：默认 ollama、无 key；技能档位：由 ppt-mode 推导
                "tool", "ollama", "", "", "ask");
    }

    private static String text(int n) {
        return "x".repeat(n);
    }

    @Test
    @DisplayName("锚点：第 1 条 user 经过 30 轮折叠后仍在首位，且内容没丢")
    void anchorSurvivesFolding() {
        ConversationMemory mem = new ConversationMemory(props(2000, 2000));
        mem.append("s", ChatMessage.user("任务目标：记住代号 ALPHA-7"));
        for (int turn = 0; turn < 30; turn++) {
            mem.append("s", ChatMessage.user(text(1500)));
            mem.append("s", ChatMessage.assistant(text(600)));
        }
        List<ChatMessage> h = mem.history("s");
        assertEquals("user", h.get(0).role(), "首位不是 user");
        assertTrue(h.get(0).content().contains("ALPHA-7"),
                "锚点内容被淘汰了，实际是：" + h.get(0).content());
        assertTrue(mem.summaryText("s").contains("已压缩"), "折叠了却没有摘要");
    }

    @Test
    @DisplayName("折叠：超预算回收最早一轮，摘要同时在长")
    void foldsOldestTurn() {
        ConversationMemory mem = new ConversationMemory(props(3000, 2000));
        for (int turn = 0; turn < 6; turn++) {
            mem.append("s", ChatMessage.user(text(1200)));
            mem.append("s", ChatMessage.assistant(text(600)));
        }
        // 6 轮 × 2 条 = 12 条，折叠后必须少于这个数
        assertTrue(mem.history("s").size() < 12, "没有发生折叠，条数=" + mem.history("s").size());
        assertTrue(mem.summaryText("s").contains("已压缩"), "摘要没生成");
    }

    @Test
    @DisplayName("按轮折叠：任何 tool 消息前面都有带 tool_calls 的 assistant（否则端点直接报错）")
    void neverOrphansToolMessage() {
        ConversationMemory mem = new ConversationMemory(props(2500, 2000));
        mem.append("s", ChatMessage.user("读文件"));
        for (int turn = 0; turn < 10; turn++) {
            mem.append("s", ChatMessage.assistant("",
                    List.of(new ChatMessage.ToolCall("read_file", "{\"path\":\"a.txt\"}"))));
            mem.append("s", ChatMessage.tool("[已执行 read_file，返回 5000 字符]", "read_file"));
            mem.append("s", ChatMessage.assistant("ok " + turn));
            mem.append("s", ChatMessage.user(text(900)));
        }
        boolean sawCaller = false;
        int idx = 0;
        for (ChatMessage m : mem.history("s")) {
            if ("assistant".equals(m.role()) && m.hasToolCalls()) sawCaller = true;
            if ("tool".equals(m.role())) {
                assertTrue(sawCaller, "第 " + idx + " 条是孤立 tool 消息，前面没有带 tool_calls 的 assistant");
            }
            idx++;
        }
    }

    @Test
    @DisplayName("只有一轮时不折叠：宁可超预算，也不把自己正在进行的这轮删掉")
    void keepsSingleHugeTurn() {
        ConversationMemory mem = new ConversationMemory(props(1000, 2000));
        mem.append("s", ChatMessage.user(text(500)));
        mem.append("s", ChatMessage.user(text(9000)));
        assertEquals(2, mem.size("s"), "单轮被折掉了");
        assertTrue(mem.summaryText("s").isBlank(), "单轮不该产生摘要");
    }

    @Test
    @DisplayName("锚点超长时截断而不淘汰")
    void truncatesLongAnchor() {
        ConversationMemory mem = new ConversationMemory(props(8000, 100));
        mem.append("s", ChatMessage.user(text(5000)));
        String anchor = mem.history("s").get(0).content();
        assertTrue(anchor.length() < 300, "锚点没截断，长度=" + anchor.length());
        assertTrue(anchor.contains("任务目标已截断"), "截断没留标记");
    }

    @Test
    @DisplayName("reset 后记忆与外层会话互不影响")
    void resetClearsOnlyTargetSession() {
        ConversationMemory mem = new ConversationMemory(props(8000, 2000));
        mem.append("a", ChatMessage.user("会话 A"));
        mem.append("b", ChatMessage.user("会话 B"));
        mem.reset("a");
        assertTrue(mem.history("a").isEmpty(), "A 没清掉");
        assertFalse(mem.history("b").isEmpty(), "B 被误清");
    }
}
