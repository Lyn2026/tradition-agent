package local.tradition.memory;

import local.tradition.llm.ChatMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 结构化摘要的抽取规则。
 *
 * <p>这里最值得锁的是"从指针里取回真实字符数"——曾经写成 content.length()，
 * 结果 1922 字符的文件在摘要里变成"已读 94 字符"（94 是指针自身的长度），
 * 模型据此判断文件很小、不再续读。规则摘要不调模型，所以这个错误不会自己消失，只能靠断言钉住。
 */
class SessionSummaryTest {

    private static ChatMessage called(String name, String args) {
        return ChatMessage.assistant("", List.of(new ChatMessage.ToolCall(name, args)));
    }

    @Test
    @DisplayName("指针里的真实字符数被取回，而不是指针自身长度")
    void readsRealCharCountFromPointer() {
        SessionSummary summary = new SessionSummary();
        String pointer = "[已执行 read_file({\"path\":\"note.txt\"})，返回 1922 字符，正文已移出上下文"
                + "｜首行：[第 1-100 行 / 共 100 行]｜需要正文请重新调用该工具]";

        summary.absorb(List.of(
                called("read_file", "{\"path\":\"note.txt\"}"),
                ChatMessage.tool(pointer, "read_file")));

        String rendered = summary.render();
        assertTrue(rendered.contains("1922"), "没取回真实字符数，摘要=" + rendered);
    }

    @Test
    @DisplayName("失败尝试单独成栏，且保留 ERROR 首行")
    void recordsFailuresSeparately() {
        SessionSummary summary = new SessionSummary();
        summary.absorb(List.of(
                called("run_shell", "{\"command\":\"npm run build\"}"),
                ChatMessage.tool("ERROR: 命令超时（>60s）已终止\n[超时前收到 19 字符]", "run_shell")));

        String rendered = summary.render();
        assertTrue(rendered.contains("失败尝试"), "没有失败栏：" + rendered);
        assertTrue(rendered.contains("超时"), "失败原因没留下：" + rendered);
        assertTrue(rendered.contains("不要重复"), "缺少'别重复试'的提示：" + rendered);
    }

    @Test
    @DisplayName("用户问过单独成栏：折叠后仍知道对话主线")
    void keepsUserAsks() {
        SessionSummary summary = new SessionSummary();
        summary.absorb(List.of(
                ChatMessage.user("把 note.txt 里的待办整理成周报"),
                ChatMessage.assistant("好的")));

        String rendered = summary.render();
        assertTrue(rendered.contains("用户问过"), "没有用户问题栏：" + rendered);
        assertTrue(rendered.contains("周报"), "主线丢了：" + rendered);
    }

    @Test
    @DisplayName("确定性：同样的轮次折叠两次，渲染结果逐字符相同")
    void renderIsDeterministic() {
        List<ChatMessage> turn = List.of(
                ChatMessage.user("读 a.txt"),
                called("read_file", "{\"path\":\"a.txt\"}"),
                ChatMessage.tool("[已执行 read_file({\"path\":\"a.txt\"})，返回 5000 字符，正文已移出上下文｜首行：hello]",
                        "read_file"),
                ChatMessage.assistant("读完了"));

        SessionSummary a = new SessionSummary();
        a.absorb(turn);
        SessionSummary b = new SessionSummary();
        b.absorb(turn);

        assertEquals(a.render(), b.render(), "同样输入渲染出不同摘要，前缀缓存会失效");
    }

    @Test
    @DisplayName("没折叠过任何轮次时渲染为空串（不能白占 system 预算）")
    void emptyBeforeAnyFold() {
        assertEquals("", new SessionSummary().render());
    }

    @Test
    @DisplayName("轮数累计正确")
    void countsFoldedTurns() {
        SessionSummary summary = new SessionSummary();
        summary.absorb(List.of(ChatMessage.user("第一轮"), ChatMessage.assistant("好")));
        summary.absorb(List.of(ChatMessage.user("第二轮"), ChatMessage.assistant("好")));
        assertTrue(summary.render().contains("2 轮"), "轮数不对：" + summary.render());
    }
}
