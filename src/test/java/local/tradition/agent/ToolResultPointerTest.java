package local.tradition.agent;

import local.tradition.llm.ChatMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 指针化：把可以重取的工具结果换成一句"执行过 X，返回 N 字符"。
 *
 * <p>两条硬约束：文案必须逐字符确定（否则前缀缓存每轮都 miss），
 * 并且只能碰"重取结果不变"的工具（run_shell 重跑有副作用，不能换）。
 */
class ToolResultPointerTest {

    private static ChatMessage caller(String... namesAndArgs) {
        List<ChatMessage.ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < namesAndArgs.length; i += 2) {
            calls.add(new ChatMessage.ToolCall(namesAndArgs[i], namesAndArgs[i + 1]));
        }
        return ChatMessage.assistant("", calls);
    }

    @Test
    @DisplayName("白名单：只有可重取工具能指针化，run_shell / write_file 不行")
    void retrievableWhitelist() {
        assertTrue(ToolResultPointer.retrievable("read_file"));
        assertTrue(ToolResultPointer.retrievable("list_dir"));
        // 重跑一条命令可能重复写文件、删目录、发请求，指针文案会诱导模型再执行一次
        assertFalse(ToolResultPointer.retrievable("run_shell"));
        assertFalse(ToolResultPointer.retrievable("write_file"));
        assertFalse(ToolResultPointer.retrievable(null));
    }

    @Test
    @DisplayName("确定性：同样输入生成逐字符相同的指针（前缀缓存的前提）")
    void pointerIsDeterministic() {
        String a = ToolResultPointer.pointer("read_file", "{\"path\":\"a.txt\"}", "第一行\n第二行\n");
        String b = ToolResultPointer.pointer("read_file", "{\"path\":\"a.txt\"}", "第一行\n第二行\n");
        assertEquals(a, b, "两次生成了不同的指针，缓存必 miss");
    }

    @Test
    @DisplayName("只指针化可重取工具：run_shell 的大结果必须保持原文")
    void skipsNonRetrievableTools() {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(caller("run_shell", "{\"command\":\"dir\"}", "read_file", "{\"path\":\"a.txt\"}"));
        msgs.add(ChatMessage.tool("y".repeat(5000), "run_shell"));
        msgs.add(ChatMessage.tool("z".repeat(5000), "read_file"));

        ToolResultPointer.apply(msgs, 1200, 0);

        assertEquals(5000, msgs.get(1).content().length(), "run_shell 被指针化了——重跑有副作用，这是错的");
        assertTrue(msgs.get(2).content().startsWith("[已执行 read_file"), "read_file 没被指针化");
    }

    @Test
    @DisplayName("保留最近 N 条：正在用的那一条不换")
    void keepsRecentUntouched() {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(caller("read_file", "{}", "read_file", "{}", "read_file", "{}"));
        msgs.add(ChatMessage.tool("a".repeat(3000), "read_file"));
        msgs.add(ChatMessage.tool("b".repeat(3000), "read_file"));
        msgs.add(ChatMessage.tool("c".repeat(3000), "read_file"));

        ToolResultPointer.apply(msgs, 1200, 1);

        assertEquals(3000, msgs.get(3).content().length(), "keepRecent=1，最后一条必须完整");
        assertTrue(msgs.get(1).content().startsWith("[已执行"), "第 1 条应被换");
        assertTrue(msgs.get(2).content().startsWith("[已执行"), "第 2 条应被换");
    }

    @Test
    @DisplayName("幂等：连跑两次，第二次不再回收（已是指针的不会再被处理）")
    void applyIsIdempotent() {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(caller("read_file", "{}"));
        msgs.add(ChatMessage.tool("q".repeat(4000), "read_file"));
        msgs.add(ChatMessage.assistant("done"));

        int first = ToolResultPointer.apply(msgs, 1200, 0);
        String afterFirst = msgs.get(1).content();
        int second = ToolResultPointer.apply(msgs, 1200, 0);

        assertTrue(first > 0, "第一次没回收");
        assertEquals(0, second, "第二次不该再回收");
        assertEquals(afterFirst, msgs.get(1).content(), "第二次改写了内容");
    }

    @Test
    @DisplayName("门槛：小于 minChars 的结果不换（指针自己也要几十字符）")
    void respectsMinChars() {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(caller("read_file", "{}"));
        msgs.add(ChatMessage.tool("short", "read_file"));
        msgs.add(ChatMessage.assistant("done"));

        assertEquals(0, ToolResultPointer.apply(msgs, 1200, 0));
        assertEquals("short", msgs.get(1).content());
    }

    @Test
    @DisplayName("只碰 tool 消息：user / assistant / system 的内容一个字节都不能动")
    void neverTouchesConversationText() {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(ChatMessage.system("s".repeat(3000)));
        msgs.add(ChatMessage.user("u".repeat(3000)));
        msgs.add(ChatMessage.assistant("a".repeat(3000)));
        String before = msgs.get(0).content() + msgs.get(1).content() + msgs.get(2).content();

        ToolResultPointer.apply(msgs, 10, 0);

        assertEquals(before, msgs.get(0).content() + msgs.get(1).content() + msgs.get(2).content(),
                "对话正文被指针化了");
    }
}
