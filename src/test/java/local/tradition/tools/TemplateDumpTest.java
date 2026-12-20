package local.tradition.tools;

import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.junit.jupiter.api.Test;

import java.awt.geom.Rectangle2D;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 临时分析器：递归 dump 一个 pptx 模板里所有"带文字的形状"。
 *
 * <p>为什么要递归：商业模板常把标题、正文塞进组合（XSLFGroupShape），
 * 只遍历顶层 shapes 会以为整页没有文字。套模板前必须先看清
 * 每个文字槽位的坐标和尺寸，否则无法判断替换后会不会溢出。
 *
 * <p>只打印，不做断言；模板不存在时跳过，不污染正常测试。
 */
class TemplateDumpTest {

    private static final String DEFAULT = "skills/build-ppt-for-reports/references/template/简约商务.pptx";
    private static final int MAX_PER_SLIDE = 14;

    @Test
    void dump() throws Exception {
        // 用系统属性指定要 dump 的文件，方便把同一套分析器用在校验"生成结果"上，
        // 不必改代码：mvn test -Dtest=TemplateDumpTest -Dppt.dump=xxx.pptx -Dppt.dump.out=target/x.txt
        Path TEMPLATE = Path.of(System.getProperty("ppt.dump", DEFAULT));
        Path OUT = Path.of(System.getProperty("ppt.dump.out", "target/template-dump.txt"));
        if (!Files.exists(TEMPLATE)) {
            System.out.println("[skip] 模板不存在：" + TEMPLATE.toAbsolutePath());
            return;
        }
        // 结果同时写 UTF-8 文件：Windows 控制台代码页会把中文打成乱码，
        // 而模板分析的关键信息就是文字内容，必须能读清楚。
        StringBuilder log = new StringBuilder();
        try (XMLSlideShow ppt = new XMLSlideShow(new FileInputStream(TEMPLATE.toFile()))) {
            log.append("=== PAGE ").append((int) ppt.getPageSize().getWidth()).append(" x ")
                    .append((int) ppt.getPageSize().getHeight())
                    .append(" | slides=").append(ppt.getSlides().size()).append(" ===\n");
            int i = 0;
            for (XSLFSlide s : ppt.getSlides()) {
                i++;
                int[] counter = {0};
                StringBuilder body = new StringBuilder();
                walk(s.getShapes(), 0, counter, body);
                log.append("\n--- slide ").append(i).append("  文字形状=").append(counter[0])
                        .append("  顶层形状=").append(s.getShapes().size()).append(" ---\n");
                log.append(body);
            }
        }
        Files.createDirectories(OUT.getParent());
        Files.writeString(OUT, log.toString());
        System.out.println("[written] " + OUT + ", " + log.length() + " chars");
    }

    private void walk(List<XSLFShape> shapes, int depth, int[] counter, StringBuilder body) {
        for (XSLFShape sh : shapes) {
            if (sh instanceof XSLFGroupShape g) {
                walk(g.getShapes(), depth + 1, counter, body);
                continue;
            }
            if (!(sh instanceof XSLFTextShape ts)) continue;
            String t = ts.getText();
            if (t == null || t.isBlank()) continue;
            if (counter[0] >= MAX_PER_SLIDE) {
                counter[0]++;
                continue;
            }
            counter[0]++;
            Rectangle2D a = ts.getAnchor();
            // 字号决定"这个框该放标题还是正文"：模板里的大号英文装饰字（40pt 以上）
            // 不能拿来填中文标题，塞进去必然溢出。取首个 run 的字号即可，模板里同框字号一般统一。
            double fs = -1;
            if (!ts.getTextParagraphs().isEmpty() && !ts.getTextParagraphs().get(0).getTextRuns().isEmpty()) {
                fs = ts.getTextParagraphs().get(0).getTextRuns().get(0).getFontSize();
            }
            String flat = t.replace("\n", "⏎");
            if (flat.length() > 40) flat = flat.substring(0, 40) + "…";
            body.append(String.format("   %s%s x=%.0f y=%.0f w=%.0f h=%.0f fs=%.0f | %s%n",
                    "  ".repeat(depth), ts.getClass().getSimpleName().replace("XSLF", "").replace("Shape", ""),
                    a.getX(), a.getY(), a.getWidth(), a.getHeight(), fs, flat));
        }
        if (counter[0] > MAX_PER_SLIDE) {
            body.append("   ...（还有 ").append(counter[0] - MAX_PER_SLIDE).append(" 个文字形状未列出）\n");
            counter[0] = MAX_PER_SLIDE;
        }
    }
}
