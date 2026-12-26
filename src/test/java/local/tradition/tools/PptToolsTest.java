package local.tradition.tools;

import local.tradition.config.AgentProperties;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * generate_pptx 的契约测试：产出物必须能被 POI 重新打开，页数必须对得上。
 * 用回读而不是只看"文件存在"——写坏的 zip 也能有几 KB。
 */
class PptToolsTest {

    @TempDir
    Path tmp;

    /** 其余字段全走 compact constructor 的默认值，只把产物目录指到临时目录；模板留空走内置版式。 */
    private PptTools tools() {
        AgentProperties props = new AgentProperties(null, null, 0, false, 0, 0, null, 0, null, 0,
                null, null, null, null, 0, 0, 0, 0, tmp.toString(), 0,
                "", 0, 0, "", 0,
                // PPT 路线默认 tool；模型接入默认 ollama、无 key；技能档位由 ppt-mode 推导
                "tool", "ollama", "", "", "ask");
        return new PptTools(props, new TemplatePptWriter());
    }

    private int pageCount(Path file) throws Exception {
        try (XMLSlideShow ppt = new XMLSlideShow(Files.newInputStream(file))) {
            return ppt.getSlides().size();
        }
    }

    @Test
    void parsesLineFormatAndWritesValidPptx() throws Exception {
        String r = tools().generatePptx("Q4 销售汇报", "2026 财年",
                "结论|营收 1.2 亿;同比增长 18%\n关键发现|华东贡献 46%;新品占比 21%",
                "q4.pptx");

        Path file = tmp.resolve("q4.pptx");
        assertTrue(Files.exists(file), "文件应存在");
        assertTrue(r.contains("共 3 页"), "返回值应报告总页数，实际：" + r);
        assertEquals(3, pageCount(file), "封面 1 + 内容 2");
    }

    @Test
    void parsesJsonArrayFormat() throws Exception {
        tools().generatePptx("技术汇报", "",
                "[{\"heading\":\"背景\",\"bullets\":[\"旧链路 3 个服务\",\"延迟 400ms\"]},"
                        + "{\"heading\":\"方案\",\"bullets\":[\"合并为 1 个\"]}]",
                "tech.pptx");

        assertEquals(3, pageCount(tmp.resolve("tech.pptx")));
    }

    @Test
    void rejectsPathOutsideOutputRoot() {
        // 写文件类工具必须自己兜住边界，不能指望模型"不会传 C 盘路径"
        assertThrows(IllegalArgumentException.class,
                () -> tools().generatePptx("t", "", "a|b", "C:/Windows/evil.pptx"));
    }

    @Test
    void rejectsTwoLevelEscape() {
        assertThrows(IllegalArgumentException.class,
                () -> tools().generatePptx("t", "", "a|b", "../../escape.pptx"));
    }

    @Test
    void rejectsEmptySlides() {
        assertThrows(IllegalArgumentException.class,
                () -> tools().generatePptx("t", "", "   ", "e.pptx"));
    }

    @Test
    void appendsPptxSuffixWhenMissing() throws Exception {
        tools().generatePptx("周报", "", "本周|完成 A", "weekly");
        assertTrue(Files.exists(tmp.resolve("weekly.pptx")));
    }

    @Test
    void reportsOverwriteInsteadOfSilentlyReplacing() throws Exception {
        PptTools t = tools();
        String first = t.generatePptx("Q4", "", "结论|营收 1.2 亿", "same.pptx");
        String second = t.generatePptx("Q4", "", "结论|营收 1.5 亿", "same.pptx");
        assertFalse(first.contains("覆盖"), "首次写入不该提示覆盖，实际：" + first);
        assertTrue(second.contains("覆盖"), "覆盖必须回执，实际：" + second);
    }

    @Test
    void fallsBackToNewNameWhenTargetIsLocked() throws Exception {
        // 真实场景是 PowerPoint 打开着目标文件；这里用同名目录占位，
        // 同样走 Files.newOutputStream 抛 FileSystemException 的那条路径。
        Files.createDirectory(tmp.resolve("busy.pptx"));

        String r = tools().generatePptx("Q4", "", "结论|营收 1.2 亿", "busy.pptx");

        assertTrue(Files.exists(tmp.resolve("busy_2.pptx")), "被占用时应自动改名另存");
        assertTrue(r.contains("已自动另存为"), "回执要说明改名，实际：" + r);
        assertEquals(2, pageCount(tmp.resolve("busy_2.pptx")));
    }
}
