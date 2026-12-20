package local.tradition.tools;

import org.apache.poi.sl.usermodel.PaintStyle;
import org.apache.poi.sl.usermodel.TextParagraph.TextAlign;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSimpleShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.awt.geom.Rectangle2D;
import java.io.FileInputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 套模板写 PPT：打开一份现成 .pptx，删掉用不上的页，只替换文字，图形/配色/图片全部保留。
 *
 * <p>为什么是"改文字"而不是"照版式重建"：
 * POI 的 XMLSlideShow 没有 cloneSlide，用 slide layout 新建页再塞占位符，
 * 图片关系、占位符索引、字重都很容易错。而模板里每个文字框的坐标、字号、颜色都是设计好的，
 * 直接把文字替进去，等于让设计稿复用，风险最低、效果最接近人工排版。
 *
 * <p>槽位怎么认：不写死"第几个框填什么"，而是靠字号分层——
 * 页眉 24pt 以上、装饰英文、卡片标题 12~14pt、正文 8~12pt 是这类商务模板的通用规律。
 * 换一份同风格的模板，同一套规则仍然适用，不需要重新编号。
 *
 * <p>已知边界：组合（XSLFGroupShape）内的子形状坐标是相对父组的，
 * 这里不做比例尺换算，只用"父组的绝对坐标 + 组内相对坐标"做排序键。
 * 对常规线性排版的组（目录四项、年份四列）足够；对带缩放的嵌套组可能顺序不完美。
 */
@Component
public class TemplatePptWriter {

    /** 字号下限：再小就看不清了，宁可略微溢出也不缩到 5pt。 */
    private static final double MIN_FS = 6.0;

    /**
     * 页面角色到模板页号的映射（页号从 1 开始）。
     * toc / ending 传 0 表示不用那一页。
     */
    public record PagePlan(int cover, int toc, List<Integer> content, int ending) {
        public PagePlan {
            content = content == null ? List.of() : List.copyOf(content);
        }

        public boolean usable() {
            return cover > 0 && !content.isEmpty();
        }

        Set<Integer> keep() {
            Set<Integer> s = new LinkedHashSet<>();
            if (cover > 0) s.add(cover);
            if (toc > 0) s.add(toc);
            for (int p : content) if (p > 0) s.add(p);
            if (ending > 0) s.add(ending);
            return s;
        }
    }

    /**
     * 排序用的槽位：外层 (oy, ox) 是所属组的绝对坐标，内层 (iy, ix) 是形状自身坐标。
     *
     * <p>{@code latin} 在收集时就算好并快照下来：清空占位语之后形状文字变空，
     * 再拿 {@code getText()} 现场判断会一律判成"非中文"，那些槽位就再也填不进去了。
     */
    private record Slot(XSLFTextShape shape, double oy, double ox, double iy, double ix, boolean latin) {}

    /**
     * 按计划裁剪页并填充文字，返回可直接写盘的 XMLSlideShow（调用方负责关闭）。
     */
    public XMLSlideShow build(Path template, String title, String subtitle,
                              List<String> headings, List<List<String>> bullets,
                              PagePlan plan) throws Exception {
        XMLSlideShow ppt = new XMLSlideShow(new FileInputStream(template.toFile()));
        try {
            Set<Integer> keep = plan.keep();
            // 必须从后往前删：removeSlide 会让后面的索引整体前移，正序删会漏页
            for (int page = ppt.getSlides().size(); page >= 1; page--) {
                if (!keep.contains(page)) ppt.removeSlide(page - 1);
            }

            List<Integer> kept = new ArrayList<>(keep);
            Collections.sort(kept);
            Map<Integer, XSLFSlide> byPage = new LinkedHashMap<>();
            List<XSLFSlide> left = ppt.getSlides();
            for (int i = 0; i < kept.size() && i < left.size(); i++) {
                byPage.put(kept.get(i), left.get(i));
            }

            if (plan.cover() > 0) fillCover(byPage.get(plan.cover()), title, subtitle);
            // 模型给的 slides 第 1 项就是封面（标题 + 副标题），最后一项常是结束页，
            // 这两项都不该占目录条目、也不该当第一个内容页的页眉。
            // 判据：条数多出内容页槽位数时，说明多出来的是封面/结束页，跳过第 1 项。
            int offset = headings.size() > plan.content().size() ? 1 : 0;
            List<String> tocHeads = offset < headings.size() ? headings.subList(offset, headings.size()) : headings;
            if (plan.toc() > 0) fillToc(byPage.get(plan.toc()), tocHeads);
            for (int i = 0; i < plan.content().size(); i++) {
                int idx = i + offset;
                String heading = idx < headings.size() ? headings.get(idx) : "";
                if (heading == null || heading.isBlank()) heading = title;
                List<String> items = idx < bullets.size() ? bullets.get(idx) : List.of();
                fillContent(byPage.get(plan.content().get(i)), heading, items);
            }
            // 结束页不填内容，但那段 7pt 的「YOUR CONTENT IS ENTERED HERE...」提示语得清掉，
            // 否则最后一页赫然一段没删干净的模板英文
            if (plan.ending() > 0) clearGuides(byPage.get(plan.ending()));
            return ppt;
        } catch (Exception e) {
            try {
                ppt.close();
            } catch (Exception ignored) {
                // 关闭失败不掩盖原始异常
            }
            throw e;
        }
    }

    // ---------------- 逐页填充 ----------------

    private void fillCover(XSLFSlide slide, String title, String subtitle) {
        if (slide == null) return;
        List<Slot> all = slots(slide);

        // 主标题 = 字号最大的中文块。封面上的 22pt "MINIMAL/BUSINESS" 是英文装饰，会被 latin 标记排除
        Slot main = null;
        double best = -1;
        for (Slot s : all) {
            if (s.latin()) continue;
            double f = fs(s.shape());
            if (f > best) {
                best = f;
                main = s;
            }
        }
        if (main == null) return;
        setText(slide, main.shape(), title);

        if (subtitle == null || subtitle.isBlank()) return;
        // 副标题 = 封面上字号最小的英文占位块（模板里是 7pt 那一段），直接顶掉它的提示语
        Slot sub = null;
        double minFs = Double.MAX_VALUE;
        for (Slot s : all) {
            if (s == main) continue;
            if (!s.latin()) continue;
            double f = fs(s.shape());
            if (f > 0 && f <= 12 && f < minFs) {
                minFs = f;
                sub = s;
            }
        }
        if (sub != null) setText(slide, sub.shape(), subtitle);
    }

    /**
     * 清掉模板自带的占位提示，否则成品里会混着「在此添加标题」「请输入标题文字」
     * 和「PLEASE ENTER THE CONTENT…」这些假字，一眼就看得出是没改完的模板。
     *
     * <p>哪些不能动：32pt 页眉、40pt 以上装饰大字、22pt 英文版式词、35x17 的图表轴标签
     * （「1月份」是图表的一部分，清掉图表就废了）。
     */
    private void clearGuides(XSLFSlide slide) {
        for (Slot s : slots(slide)) {
            String raw = s.shape().getText().strip();
            if (raw.isEmpty()) continue;
            double f = fs(s.shape());
            Rectangle2D a = s.shape().getAnchor();
            boolean hit;
            if (s.latin()) {
                // 7~8pt 的长英文是「请填写内容」提示语；BUSINESS / LOGO 这类短词是设计元素
                hit = f <= 8 && raw.length() > 18;
            } else {
                // 中文占位词集中在小标题/正文档（10~18pt）且框够大；再小的就是轴标签，保持原样
                hit = f >= 10 && f <= 18 && a.getWidth() >= 60 && a.getHeight() >= 18;
            }
            if (!hit) continue;
            // 只把 run 的文字置空，不重建段落——走 setText 会把原字号/字体一起丢掉，
            // 之后回填时 baseFs 取了默认值，卡片标题就会莫名其妙变成 17pt。
            for (XSLFTextParagraph p : s.shape().getTextParagraphs()) {
                for (XSLFTextRun r : p.getTextRuns()) r.setText("");
            }
        }
    }

    private void fillToc(XSLFSlide slide, List<String> headings) {
        if (slide == null) return;
        List<Slot> all = slots(slide);   // 先快照：清空占位语后空形状会被 collect 跳过
        clearGuides(slide);
        // 目录条目取 20~34pt 的中文块："目录"本身是 60pt，正文说明是 7pt，都不会误入
        List<Slot> items = all.stream()
                .filter(s -> !s.latin())
                .filter(s -> fs(s.shape()) >= 20 && fs(s.shape()) <= 34)
                .toList();
        // 模板里四个条目的原字号不一定一致（28/20/20/20），照搬会让其中一条明显偏大。
        // 先统一成最小那个再交给 setText——顺序不能反，setText 里面的 fit 是按原字号收敛的，
        // 事后再强改字号会把收敛结果覆盖掉，长标题就会直接冲出框外。
        double unified = items.stream().mapToDouble(s -> fs(s.shape())).filter(f -> f > 0).min().orElse(0);
        for (int i = 0; i < items.size(); i++) {
            if (unified > 0) forceFontSize(items.get(i).shape(), unified);
            setText(slide, items.get(i).shape(), i < headings.size() ? headings.get(i) : "");
        }
    }

    private void fillContent(XSLFSlide slide, String heading, List<String> bullets) {
        if (slide == null) return;
        List<Slot> all = slots(slide);   // 必须先快照，原因见 fillToc
        clearGuides(slide);

        // 页眉：靠顶部（y<70）、24pt 以上、中文
        Slot header = null;
        for (Slot s : all) {
            if (s.latin()) continue;
            if (s.iy() < 70 && fs(s.shape()) >= 24) {
                header = s;
                break;
            }
        }
        if (header != null) {
            setText(slide, header.shape(), heading);
            // 页眉强制左对齐：模板原本是两端对齐，标题一旦折行，第二行会被拉成"比    分    析"，
            // 字距散到整行宽，比标题本身的问题更显眼
            for (XSLFTextParagraph p : header.shape().getTextParagraphs()) p.setTextAlign(TextAlign.LEFT);
        }

        // 内容槽位：中文、4~20pt，排除页眉。
        // 英文装饰（BUSINESS / 2O2X / YOUR CONTENT…）一律不动——它们是版式的一部分，
        // 换成中文会把 20~40pt 的装饰框撑爆，视觉效果比留英文更糟。
        //
        // 两档尺寸：宽槽（>=140 x >=30）装整句；80~140 宽的是卡片小标题位，留空。
        // 35x17 那类轴标签两档都不算，保持模板原文。
        //
        // 还有一条躲不开的坑：20pt 以上的英文装饰字常常撑出自己那个文本框
        // （"BUSINESS TITLE" 28pt 塞 208pt 宽的框根本装不下），盖住右侧紧邻的正文。
        // 所以把这些装饰框按 1.5 倍宽划成禁区，正文不往里放。
        List<Rectangle2D> gaps = all.stream()
                .filter(s -> s.latin() && fs(s.shape()) >= 20)
                .map(s -> s.shape().getAnchor())
                .filter(Objects::nonNull)
                .map(r -> (Rectangle2D) new Rectangle2D.Double(
                        r.getX(), r.getY(), r.getWidth() * 1.5, r.getHeight()))
                .toList();

        Slot hd = header;
        List<Slot> wide = all.stream()
                .filter(s -> s != hd)
                .filter(s -> !s.latin())
                .filter(s -> {
                    double f = fs(s.shape());
                    return f >= 4 && f <= 20;
                })
                .filter(s -> {
                    Rectangle2D a = s.shape().getAnchor();
                    return a.getWidth() >= 140 && a.getHeight() >= 30;
                })
                .filter(s -> {
                    Rectangle2D a = s.shape().getAnchor();
                    for (Rectangle2D g : gaps) if (g.intersects(a)) return false;
                    return true;
                })
                .toList();

        // 大段正文框（高 ≥ 90）能装好几行，把多出来的要点都给它；
        // 小卡片一槽一条。不这么分，386x114 的大框只放一句，整页看上去空了一半。
        int idx = 0;
        for (int i = 0; i < wide.size(); i++) {
            Slot s = wide.get(i);
            int restSlots = wide.size() - i - 1;
            int take = 1;
            if (s.shape().getAnchor().getHeight() >= 90 && bullets.size() > restSlots + 1) {
                take = bullets.size() - idx - restSlots;
            }
            List<String> part = new ArrayList<>();
            for (int k = 0; k < take && idx < bullets.size(); k++) {
                String b = bullets.get(idx++).strip();
                // 不加 "· " 前缀：模板这些正文框本来就有段落项目符号，再加一层会变成「· · 华东…」
                if (!b.isEmpty()) part.add(b);
            }
            setText(slide, s.shape(), String.join("\n", part));
        }
    }

    /** 只改字号、不动文字（目录条目统一字号用）。 */
    private static void forceFontSize(XSLFTextShape ts, double size) {
        for (XSLFTextParagraph p : ts.getTextParagraphs()) {
            for (XSLFTextRun r : p.getTextRuns()) r.setFontSize(size);
        }
    }

    // ---------------- 文本与样式 ----------------

    /**
     * 替换文字并尽量保留原样式。
     *
     * <p>为什么不用 {@code setText} 一把梭：它会清掉原有段落，新 run 不带字体/颜色，
     * 结果就是模板设计好的字重和配色全丢。这里先记住首个 run 的样式，重建后再套回去。
     *
     * <p>字号按可用面积重算：模板框尺寸固定，换成长文本必然溢出，
     * 缩字号是唯一不会破坏版面的做法（开方收敛，避免一次缩过头）。
     */
    private void setText(XSLFSlide slide, XSLFTextShape ts, String text) {
        // 模型给的条目常带 "标题|正文" 这类分隔符，落成 "…44.1%|" 的脏字符；
        // 【】 是它惯用的强调括号，混进标题会变成「【核心总览」这种半截符号，一并去掉
        String value = text == null ? "" : text.strip()
                .replace("【", "").replace("】", "")
                .replaceAll("^[|;；、,，\\s]+", "")
                .replaceAll("[|;；、,，\\s]+$", "");

        double baseFs = 14;
        String font = null;
        Boolean bold = null;
        Color color = null;
        TextAlign align = null;

        List<XSLFTextParagraph> paras = ts.getTextParagraphs();
        if (!paras.isEmpty()) {
            XSLFTextParagraph p0 = paras.get(0);
            align = p0.getTextAlign();
            if (!p0.getTextRuns().isEmpty()) {
                XSLFTextRun r0 = p0.getTextRuns().get(0);
                double f = r0.getFontSize();
                if (f > 0) baseFs = f;
                font = r0.getFontFamily();
                bold = r0.isBold();
                color = solid(r0.getFontColor());
            }
        }

        ts.setText(value);
        if (value.isEmpty()) return;

        XSLFTextParagraph p = ts.getTextParagraphs().isEmpty()
                ? ts.addNewTextParagraph() : ts.getTextParagraphs().get(0);
        if (align != null) p.setTextAlign(align);
        XSLFTextRun r = p.getTextRuns().isEmpty() ? p.addNewTextRun() : p.getTextRuns().get(0);
        r.setText(value);
        if (font != null && !font.isBlank()) r.setFontFamily(font);
        if (bold != null) r.setBold(bold);

        // 这个模板里不少正文原本是浅灰/白色（配合原设计的深色块用），换成中文后落在白底上
        // 就是"整页一个字都看不见"。只有确实压在深色填充形状上的，才敢保留原色。
        Color ink = color;
        if (ink == null || (lum(ink) > 0.85 && !onDark(slide, ts))) {
            ink = new Color(0x3C, 0x3C, 0x3C);
        }
        r.setFontColor(ink);

        Rectangle2D a = ts.getAnchor();
        r.setFontSize(fit(baseFs, value,
                a == null ? 0 : a.getWidth(), a == null ? 0 : a.getHeight()));
    }

    private static double fit(double fs, String text, double w, double h) {
        if (fs <= 0) fs = 12;
        if (text.isEmpty() || w <= 0 || h <= 0) return fs;
        double units = 0;
        for (char c : text.toCharArray()) {
            units += (c > 0x2E80 ? 1.0 : 0.55);   // 中文按一个字宽，西文按 0.55
        }
        double perLine = Math.max(1, Math.floor(w / fs));
        double lines = Math.ceil(units / perLine);
        double need = lines * fs * 1.4;           // 1.4 倍行高，留出段间距余量
        // 只有九成高度可用：按满高算会卡在换行边界上，实际渲染常常多掉一个字，
        // 结果第二行孤零零一个"）"或"。"，比整体小一号还难看
        double usable = h * 0.9;
        if (need <= usable) return fs;
        return Math.max(MIN_FS, fs * Math.sqrt(usable / need));
    }

    private static Color solid(PaintStyle ps) {
        if (ps instanceof PaintStyle.SolidPaint sp && sp.getSolidColor() != null) {
            return sp.getSolidColor().getColor();
        }
        return null;
    }

    /** 亮度：0 黑、1 白。用来判断这个字色在白底上还看不看得见。 */
    private static double lum(Color c) {
        return (0.299 * c.getRed() + 0.587 * c.getGreen() + 0.114 * c.getBlue()) / 255.0;
    }

    /** 文字中心是否落在某个深色填充形状上（红条卡片那种）。 */
    private static boolean onDark(XSLFSlide slide, XSLFTextShape ts) {
        Rectangle2D a = ts.getAnchor();
        if (a == null) return false;
        return onDark(slide.getShapes(), a.getX() + a.getWidth() / 2, a.getY() + a.getHeight() / 2);
    }

    private static boolean onDark(List<XSLFShape> shapes, double cx, double cy) {
        for (XSLFShape sh : shapes) {
            if (sh instanceof XSLFGroupShape g) {
                // 组内坐标是相对的，这里只做存在性判断，不做换算
                if (onDark(g.getShapes(), cx, cy)) return true;
                continue;
            }
            if (sh instanceof XSLFTextShape) continue;
            if (!(sh instanceof XSLFSimpleShape ss)) continue;
            Rectangle2D r = ss.getAnchor();
            if (r == null || !r.contains(cx, cy)) continue;
            try {
                Color c = solid(ss.getFillStyle().getPaint());
                if (c != null && lum(c) < 0.55) return true;
            } catch (Exception ignored) {
                // 取不到填充色就当浅色处理
            }
        }
        return false;
    }

    // ---------------- 形状收集 ----------------

    /** 页面上所有带文字的形状，按阅读顺序（上到下、左到右）排好。 */
    private List<Slot> slots(XSLFSlide slide) {
        List<Slot> out = new ArrayList<>();
        collect(slide.getShapes(), 0, 0, out);
        out.sort(Comparator.comparingDouble(Slot::oy)
                .thenComparingDouble(Slot::ox)
                .thenComparingDouble(Slot::iy)
                .thenComparingDouble(Slot::ix));
        return out;
    }

    private List<XSLFTextShape> texts(XSLFSlide slide) {
        return slots(slide).stream().map(Slot::shape).toList();
    }

    private void collect(List<XSLFShape> shapes, double oy, double ox, List<Slot> out) {
        for (XSLFShape sh : shapes) {
            if (sh instanceof XSLFGroupShape g) {
                Rectangle2D a = g.getAnchor();
                // 顶层用绝对坐标；组内沿用父组坐标当排序主键，不做比例尺换算
                double goy = (oy == 0 && ox == 0 && a != null) ? a.getY() : oy;
                double gox = (oy == 0 && ox == 0 && a != null) ? a.getX() : ox;
                collect(g.getShapes(), goy, gox, out);
                continue;
            }
            if (!(sh instanceof XSLFTextShape ts)) continue;
            String t = ts.getText();
            if (t == null || t.isBlank()) continue;
            Rectangle2D a = ts.getAnchor();
            out.add(new Slot(ts, oy, ox,
                    a == null ? 0 : a.getY(), a == null ? 0 : a.getX(), isLatin(t)));
        }
    }

    // ---------------- 小工具 ----------------

    private static double fs(XSLFTextShape ts) {
        List<XSLFTextParagraph> ps = ts.getTextParagraphs();
        if (ps.isEmpty()) return 0;
        List<XSLFTextRun> rs = ps.get(0).getTextRuns();
        if (rs.isEmpty()) return 0;
        return rs.get(0).getFontSize();
    }

    /** 纯西文/数字/符号。这类内容是模板装饰，不参与替换。 */
    private static boolean isLatin(String s) {
        if (s == null || s.isBlank()) return true;
        for (char c : s.toCharArray()) {
            if (c > 0x2E80) return false;
        }
        return true;
    }
}
