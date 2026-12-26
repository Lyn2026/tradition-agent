package local.tradition.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import local.tradition.config.AgentProperties;
import local.tradition.tool.AgentTool;
import local.tradition.tool.ToolParam;
import local.tradition.tool.ToolSideEffect;
import org.apache.poi.sl.usermodel.ShapeType;
import org.apache.poi.sl.usermodel.TextParagraph.TextAlign;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFAutoShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * PPTX 生成工具：把"标题 + 每页要点"直接落成一个 .pptx 文件。
 *
 * <p>为什么用 POI 而不是让模型写 python-pptx 脚本：
 * 模型只要"填内容"，不需要"会写库调用"。3B 现场生成一段正确的 python-pptx 脚本
 * 成功率很低（导入名、API 链、编码、路径每一步都可能错），而这里内容规整、代码固定，
 * 同样的输入每次都产出同样的文件——把不确定性关在工具里，是 function-calling 的基本分工。
 *
 * <p>为什么 slides 是 String 而不是 List：
 * ToolRegistry 的 List 参数只做 {@code List<String>}（每项 asText），
 * 嵌套对象 {@code {"heading":..,"bullets":[..]}} 会被 asText() 吞成空串。
 * 所以这里收一个字符串，内部两种格式都认：
 * <ul>
 *   <li>行格式（对弱模型友好，不需要转义引号）：{@code 页标题|要点1;要点2}</li>
 *   <li>JSON 数组（技能正文里写的契约）：{@code [{"heading":"..","bullets":[".."]}]}</li>
 * </ul>
 */
@Component
public class PptTools {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 16:9 宽屏，单位是 point（960x540 pt = 13.33x7.5 英寸），PowerPoint 新建宽屏就是这个尺寸。 */
    private static final int PAGE_W = 960;
    private static final int PAGE_H = 540;

    private static final Color NAVY = new Color(0x1F, 0x38, 0x64);
    private static final Color ACCENT = new Color(0x2E, 0x75, 0xB6);
    private static final Color INK = new Color(0x26, 0x26, 0x26);
    private static final Color MUTED = new Color(0x6B, 0x6B, 0x6B);
    private static final String FONT = "微软雅黑";

    /** 页数与要点上限：没有上限时模型会把整篇文章塞进一页，生成出来的幻灯片没人看得清。 */
    private static final int MAX_SLIDES = 15;
    private static final int MAX_BULLETS = 7;
    private static final int MAX_BULLET_CHARS = 60;

    private static final Logger log = LoggerFactory.getLogger(PptTools.class);

    private final AgentProperties props;
    private final Path outputRoot;
    private final TemplatePptWriter templateWriter;

    public PptTools(AgentProperties props, TemplatePptWriter templateWriter) {
        this.props = props;
        this.outputRoot = Paths.get(props.outputRoot()).toAbsolutePath().normalize();
        this.templateWriter = templateWriter;
    }

    @AgentTool(name = "generate_pptx",
            sideEffect= ToolSideEffect.WRITE,
            description = "生成 .pptx 演示文稿文件并保存到磁盘，返回文件绝对路径。"
                    + "用户要求做 PPT / 汇报材料 / 演示文稿时，必须调用本工具，"
                    + "禁止用 run_shell 或自己写代码生成。只需给出标题和每页要点。")
    public String generatePptx(
            @ToolParam("封面主标题") String title,
            @ToolParam("封面副标题，没有就传空字符串") String subtitle,
            @ToolParam("""
                    幻灯片内容：每页一行，格式 `页标题|要点1;要点2;要点3`。
                    也可以用 JSON 数组 [{"heading":"页标题","bullets":["要点1","要点2"]}]。
                    建议 4~8 页，每页 3~5 条要点，每条一句话。""") String slides,
            @ToolParam("输出文件名，直接给文件名即可，例如 Q4_Sales_Report.pptx（会自动放到输出目录）。"
                    + "不要自己拼目录路径——实测模型容易漏一层目录，导致一次失败重试。")
            String outputPath) {

        String docTitle = blank(title) ? "汇报材料" : title.strip();
        List<Slide> parsed = parseSlides(slides);
        if (parsed.isEmpty()) {
            // 空内容不生成空壳文件：让模型回去补内容，比给它一个 1 页的废文件更有用
            throw new IllegalArgumentException("slides 为空：没有解析到任何页面。"
                    + "请按 `页标题|要点1;要点2` 每页一行的格式重新传入。");
        }

        Path out = resolveOutput(outputPath, docTitle);
        int total = Math.min(parsed.size(), MAX_SLIDES);
        // 模板可用就套模板（保留设计稿），否则退回代码内置版式。
        // 两条路径都产出同一个已填充的 XMLSlideShow，后面写盘、覆盖改名逻辑完全共用。
        Path template = templatePath();
        TemplatePptWriter.PagePlan plan = template == null ? null : templatePlan();

        List<String> heads = parsed.subList(0, total).stream().map(Slide::heading).toList();
        List<List<String>> bullets = parsed.subList(0, total).stream().map(Slide::bullets).toList();
        if (template != null && plan != null) {
            // 模板路径的页眉直接取 heading，模型把标题写成"1""2"这种序号时页面会很难看，
            // 留一条日志方便事后确认到底是模型内容问题还是套用逻辑问题
            log.info("套模板：内容页槽位 {} 个，headings={}", plan.content().size(), heads);
            log.info("slides 原文={}", slides == null ? "" :
                    (slides.replace("\n", "⏎").length() > 400
                            ? slides.replace("\n", "⏎").substring(0, 400) + "…"
                            : slides.replace("\n", "⏎")));
        }

        try (XMLSlideShow ppt = (template != null && plan != null)
                ? templateWriter.build(template, docTitle,
                        blank(subtitle) ? "" : subtitle.strip(),
                        heads, bullets, plan)
                : drawDeck(docTitle, subtitle, parsed, total)) {

            Files.createDirectories(out.getParent());
            // 同名覆盖是允许的（"再生成一版"很正常），但必须回执里说清楚。
            // 静默覆盖交付物是隐患：用户以为拿到的是两个版本，实际只剩一个。
            boolean existed = Files.exists(out);
            Path actual = writeWithFallback(ppt, out);
            long size = Files.size(actual);

            StringBuilder ret = new StringBuilder();
            ret.append("已生成 PPTX：").append(actual)
                    .append("\n共 ").append(ppt.getSlides().size()).append(" 页");
            if (template != null && plan != null) {
                ret.append("（套用模板 ").append(template.getFileName()).append("）");
            }
            ret.append("，").append(kb(size));
            if (!actual.equals(out)) {
                ret.append("\n原目标 ").append(out.getFileName())
                        .append(" 正被其他程序占用（通常是 PowerPoint / WPS 打开着），已自动另存为 ")
                        .append(actual.getFileName()).append("。不需要删除旧文件，也不需要重试。");
            } else if (existed) {
                ret.append("\n注意：该文件已存在，本次为覆盖写入（如需留档请在文件名里带版本号）");
            }
            // 明确"到此为止"：实测模型拿到成功回执后会再用 run_shell 去 type/head 检查文件，
            // 而 pptx 是二进制，读出来是乱码，它会误判成"文件损坏"然后开始删文件重建。
            ret.append("\n文件已落盘，任务到此完成。不要用 run_shell 读取或删除它（pptx 是二进制，读取只会得到乱码）。");
            return ret.toString();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("生成 PPTX 失败：" + e.getClass().getSimpleName()
                    + ": " + e.getMessage(), e);
        }
    }

    // ---------------- 模板与版式分流 ----------------

    /** 代码内置版式（没有模板时的兜底）：封面 + 每页要点 + 页脚。 */
    private XMLSlideShow drawDeck(String docTitle, String subtitle, List<Slide> parsed, int total) {
        XMLSlideShow ppt = new XMLSlideShow();
        ppt.setPageSize(new Dimension(PAGE_W, PAGE_H));
        addCover(ppt, docTitle, subtitle);
        int index = 0;
        for (Slide s : parsed.subList(0, total)) {
            index++;
            addContentSlide(ppt, s, index, total, docTitle);
        }
        return ppt;
    }

    /**
     * 模板路径。未配置或文件不存在返回 null。
     * 这里不抛错：模板配错了应该退回内置版式把 PPT 生出来，而不是让整单任务失败。
     */
    private Path templatePath() {
        String raw = props.pptTemplate();
        if (raw == null || raw.isBlank()) return null;
        Path p = Path.of(raw);
        if (!p.isAbsolute()) p = Path.of(System.getProperty("user.dir")).resolve(p);
        if (!Files.isRegularFile(p)) {
            log.warn("ppt 模板不存在，回退内置版式：{}", p);
            return null;
        }
        return p;
    }

    /** 从配置读「页号 → 角色」映射。没有内容页就等于没法套模板，返回 null 走内置版式。 */
    private TemplatePptWriter.PagePlan templatePlan() {
        List<Integer> content = new ArrayList<>();
        String raw = props.pptContentPages();
        if (raw != null) {
            for (String part : raw.split(",")) {
                String t = part.strip();
                if (t.isEmpty()) continue;
                try {
                    content.add(Integer.parseInt(t));
                } catch (NumberFormatException e) {
                    log.warn("ppt-content-pages 里的「{}」不是页号，已忽略", t);
                }
            }
        }
        TemplatePptWriter.PagePlan plan = new TemplatePptWriter.PagePlan(
                props.pptCoverPage(), props.pptTocPage(), content, props.pptEndingPage());
        return plan.usable() ? plan : null;
    }

    // ---------------- 版面 ----------------

    private void addCover(XMLSlideShow ppt, String title, String subtitle) {
        XSLFSlide slide = ppt.createSlide();
        slide.getBackground().setFillColor(NAVY);

        // 装饰条：纯色块比线条在不同阅读器里表现更稳（有的渲染器对 line width 支持不一致）
        XSLFAutoShape bar = slide.createAutoShape();
        bar.setShapeType(ShapeType.RECT);
        bar.setAnchor(new Rectangle(90, 190, 110, 8));
        bar.setFillColor(ACCENT);
        bar.setLineColor(ACCENT);

        XSLFTextBox t = slide.createTextBox();
        t.setAnchor(new Rectangle(90, 215, PAGE_W - 180, 130));
        XSLFTextParagraph p = t.addNewTextParagraph();
        p.setTextAlign(TextAlign.LEFT);
        XSLFTextRun r = p.addNewTextRun();
        r.setText(title);
        r.setFontSize(fitTitle(title));
        r.setBold(true);
        r.setFontColor(Color.WHITE);
        r.setFontFamily(FONT);

        if (!blank(subtitle)) {
            XSLFTextBox st = slide.createTextBox();
            st.setAnchor(new Rectangle(92, 350, PAGE_W - 184, 60));
            XSLFTextParagraph sp = st.addNewTextParagraph();
            XSLFTextRun sr = sp.addNewTextRun();
            sr.setText(subtitle.strip());
            sr.setFontSize(18.0);
            sr.setFontColor(new Color(0xC9, 0xD6, 0xEA));
            sr.setFontFamily(FONT);
        }
    }

    private void addContentSlide(XMLSlideShow ppt, Slide s, int index, int total, String docTitle) {
        XSLFSlide slide = ppt.createSlide();
        slide.getBackground().setFillColor(Color.WHITE);

        // 标题
        XSLFTextBox head = slide.createTextBox();
        head.setAnchor(new Rectangle(60, 42, PAGE_W - 120, 60));
        XSLFTextParagraph hp = head.addNewTextParagraph();
        XSLFTextRun hr = hp.addNewTextRun();
        hr.setText(blank(s.heading()) ? "第 " + index + " 页" : s.heading());
        hr.setFontSize(26.0);
        hr.setBold(true);
        hr.setFontColor(NAVY);
        hr.setFontFamily(FONT);

        // 标题下的分隔线：用一个 2pt 高的填充矩形，比 setLineWidth 兼容性好
        XSLFAutoShape line = slide.createAutoShape();
        line.setShapeType(ShapeType.RECT);
        line.setAnchor(new Rectangle(60, 108, PAGE_W - 120, 2));
        line.setFillColor(ACCENT);
        line.setLineColor(ACCENT);

        // 要点
        XSLFTextBox body = slide.createTextBox();
        body.setAnchor(new Rectangle(70, 132, PAGE_W - 140, PAGE_H - 200));
        List<String> bullets = s.bullets();
        double size = bullets.size() > 5 ? 17.0 : 19.0;
        if (bullets.isEmpty()) {
            XSLFTextParagraph p = body.addNewTextParagraph();
            XSLFTextRun r = p.addNewTextRun();
            r.setText("（本页无要点）");
            r.setFontSize(16.0);
            r.setFontColor(MUTED);
            r.setFontFamily(FONT);
        }
        for (String b : bullets) {
            XSLFTextParagraph p = body.addNewTextParagraph();
            p.setSpaceAfter(12.0);
            // 手写 "· " 前缀而不是 setBullet(true)：项目符号的编号格式在部分渲染器里
            // 依赖 master 的 lstStyle，缺失时会渲染成空白，手写前缀是确定性的。
            XSLFTextRun r = p.addNewTextRun();
            r.setText("· " + b);
            r.setFontSize(size);
            r.setFontColor(INK);
            r.setFontFamily(FONT);
        }

        // 页脚：文档名 + 页码，汇报材料要有这个才像成品
        XSLFTextBox foot = slide.createTextBox();
        foot.setAnchor(new Rectangle(60, PAGE_H - 42, PAGE_W - 120, 26));
        XSLFTextParagraph fp = foot.addNewTextParagraph();
        XSLFTextRun fr = fp.addNewTextRun();
        fr.setText(docTitle + "    " + index + " / " + total);
        fr.setFontSize(10.0);
        fr.setFontColor(MUTED);
        fr.setFontFamily(FONT);
    }

    /** 标题太长会顶出画布，按字数降档，而不是让它自己换行溢出。 */
    private static double fitTitle(String title) {
        int n = title == null ? 0 : title.length();
        if (n <= 18) return 40.0;
        if (n <= 26) return 34.0;
        if (n <= 36) return 28.0;
        return 24.0;
    }

    // ---------------- 解析 ----------------

    private record Slide(String heading, List<String> bullets) {}

    private List<Slide> parseSlides(String raw) {
        List<Slide> out = new ArrayList<>();
        if (blank(raw)) return out;
        String s = raw.strip();

        // 先试 JSON：技能正文里的契约是这个形状，模型照抄时能直接用
        if (s.startsWith("[")) {
            try {
                JsonNode arr = MAPPER.readTree(s);
                for (JsonNode n : arr) {
                    String heading = n.path("heading").asText(n.path("title").asText(""));
                    List<String> bullets = new ArrayList<>();
                    JsonNode bs = n.path("bullets");
                    if (bs.isArray()) bs.forEach(x -> bullets.add(cut(x.asText())));
                    out.add(new Slide(cleanHeading(heading), bullets));
                }
                if (!out.isEmpty()) return out;
            } catch (Exception ignored) {
                // JSON 不合法就落到行格式，不要因为格式小错直接失败
            }
        }

        // 兜底：3B 经常把「每页一行」写成「一行到底」——7 页用 | 串成一条，
        // 换行符一个都没有。这时候 | 的语义就从"标题|要点"变成了"页分隔"，
        // 按奇偶位置两两还原成「标题 / 要点」。不这么兜，整份汇报会塌成 1 页。
        String[] lines = s.split("\\r?\\n");
        long pipes = s.chars().filter(c -> c == '|').count();
        if (lines.length == 1 && pipes >= 3) {
            String[] seg = s.split("\\|");
            for (int i = 0; i + 1 < seg.length; i += 2) {
                String heading = cleanHeading(seg[i].strip());
                List<String> bullets = new ArrayList<>();
                for (String b : seg[i + 1].split("[;；]")) {
                    String t = b.strip();
                    if (!t.isEmpty() && bullets.size() < MAX_BULLETS) bullets.add(cut(t));
                }
                if (!heading.isEmpty() || !bullets.isEmpty()) out.add(new Slide(heading, bullets));
            }
            if (!out.isEmpty()) return out;
        }

        for (String line : lines) {
            String l = line.strip();
            if (l.isEmpty()) continue;
            // 容忍模型写成 markdown 列表："- 标题|要点"
            if (l.startsWith("- ")) l = l.substring(2).strip();
            int i = l.indexOf('|');
            String heading = (i < 0 ? l : l.substring(0, i)).strip();
            List<String> bullets = new ArrayList<>();
            if (i >= 0) {
                for (String b : l.substring(i + 1).split("[;；]")) {
                    String t = b.strip();
                    if (!t.isEmpty() && bullets.size() < MAX_BULLETS) bullets.add(cut(t));
                }
            }
            heading = cleanHeading(heading);
            if (!heading.isEmpty() || !bullets.isEmpty()) out.add(new Slide(heading, bullets));
        }
        return out;
    }

    private static String cut(String s) {
        String t = s == null ? "" : s.strip();
        // 模型有时在一条要点里再塞一个 "|"，直接落到页面上就是个生硬的竖线，换成逗号
        t = t.replace("|", "，");
        return t.length() <= MAX_BULLET_CHARS ? t : t.substring(0, MAX_BULLET_CHARS) + "…";
    }

    /**
     * 页标题清洗。
     *
     * <p>3B 爱写「区域分布页：区域营收占比分析」这种带"页："的标题，放进 32pt 页眉必然折行，
     * 折行后 PowerPoint 按两端对齐把字距拉满，一行字散到整页宽——比标题长本身还难看。
     * 所以：去掉「xx页：」前缀，再压到一句话以内。
     */
    private static String cleanHeading(String h) {
        if (h == null) return "";
        String s = h.strip();
        if (s.isEmpty()) return s;
        int i = Math.max(s.indexOf('：'), s.indexOf(':'));
        // 冒号前是短前缀（「区域销售分布：区域营收占比」里的前半截），就只留后半句：
        // 页眉宽度只够 8~10 个字，整串塞进去必然折行
        if (i > 0 && i <= 12 && i < s.length() - 1) {
            s = s.substring(i + 1).strip();
        }
        if (s.length() > 14) {
            for (String sep : new String[]{"，", "；", "。", "、"}) {
                int k = s.indexOf(sep);
                if (k > 4) {
                    s = s.substring(0, k);
                    break;
                }
            }
        }
        return s.length() > 16 ? s.substring(0, 16) : s;
    }

    // ---------------- 路径 ----------------

    /**
     * 写入文件；目标被占用时自动改名另存。
     *
     * <p>为什么不把 {@link FileSystemException} 交给模型处理：实测 3B 看到
     * "FileSystemException: 另一个程序正在使用此文件" 会理解成"文件已存在所以要删掉"，
     * 接着 run_shell 去 Remove-Item，删不掉就换命令再试，一路耗到轮数上限、任务失败。
     * 换名是本工具能自己做的确定性决策，不该做成模型的推理题。
     */
    private Path writeWithFallback(XMLSlideShow ppt, Path preferred) throws IOException {
        try {
            return writeTo(ppt, preferred);
        } catch (FileSystemException e) {
            // AccessDeniedException 是 FileSystemException 的子类，一个 catch 就够
            for (int i = 2; i <= 20; i++) {
                Path alt = preferred.resolveSibling(stem(preferred) + "_" + i + ".pptx");
                try {
                    return writeTo(ppt, alt);
                } catch (FileSystemException ignored) {
                    // 继续试下一个后缀
                }
            }
            throw e;
        }
    }

    private static Path writeTo(XMLSlideShow ppt, Path p) throws IOException {
        Files.createDirectories(p.getParent());
        try (OutputStream os = Files.newOutputStream(p)) {
            ppt.write(os);
        }
        return p;
    }

    private static String stem(Path p) {
        String n = p.getFileName().toString();
        return n.toLowerCase().endsWith(".pptx") ? n.substring(0, n.length() - 5) : n;
    }

    /**
     * 输出路径白名单：只允许落在 outputRoot 之下。
     * 模型是有能力传 {@code C:\Windows\...} 的，写文件类工具必须自己兜住边界，
     * 不能指望它"不会那么干"。
     */
    private Path resolveOutput(String raw, String title) {
        String name = blank(raw) ? safeName(title) + ".pptx" : raw.strip().replace('\\', '/');
        Path p = Paths.get(name);
        Path abs = p.isAbsolute() ? p.normalize() : outputRoot.resolve(p).normalize();
        if (!abs.startsWith(outputRoot)) {
            // 报错里直接给"正确写法"，省掉模型猜一轮：实测它会传 D:\nanbeige-model\xxx.pptx（漏一层目录）
            throw new IllegalArgumentException("输出路径必须在 " + outputRoot + " 之下，收到：" + abs
                    + "。改正方式：只传文件名，例如 Q4_Sales_Report.pptx，工具会自动放到输出目录。");
        }
        if (!abs.getFileName().toString().toLowerCase().endsWith(".pptx")) {
            abs = abs.resolveSibling(abs.getFileName() + ".pptx");
        }
        return abs;
    }

    /** 文件名去掉 Windows 不允许的字符，并带上时间戳避免同名覆盖。 */
    private static String safeName(String title) {
        String base = title == null ? "deck" : title.replaceAll("[\\\\/:*?\"<>|\\s]+", "_").strip();
        if (base.isEmpty()) base = "deck";
        if (base.length() > 40) base = base.substring(0, 40);
        return base + "_" + java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
    }

    private static String kb(long bytes) {
        return bytes < 1024 ? bytes + " B" : String.format("%.1f KB", bytes / 1024.0);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
