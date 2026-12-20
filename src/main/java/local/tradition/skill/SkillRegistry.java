package local.tradition.skill;

import local.tradition.config.AgentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 技能注册表：扫描 agent.skills-root 下每个子目录的 SKILL.local.md / SKILL.md。
 *
 * 渐进披露的三层，这里只负责第 1、2 层：
 *   1. 元数据层  —— catalogText() 只把 name + 一行 description 放进 system prompt
 *   2. 指令层    —— load(name) 返回正文，按需注入
 *   3. 资源层    —— 目录路径给模型，用现成的 read_file / run_shell 访问（FileTools 已把 skill 目录加入只读白名单）
 *
 * 为什么还要 triggers：3B 不会稳定地"自己发现该加载技能"，所以留一条确定性通道，
 * 命中就预加载。这是 webbuildagent 那边已经踩出来的结论，直接复用。
 */
@Component
public class SkillRegistry {

    private static final Logger log = LoggerFactory.getLogger(SkillRegistry.class);

    private static final int DESC_LIMIT = 160;
    /** 一次最多预加载几个技能，防止触发词全命中把上下文挤爆。 */
    private static final int MAX_PRELOAD = 2;

    /**
     * 正文注入上限，来自 {@code agent.skill-body-limit}。
     *
     * <p>超了截断而不是报错：技能是"规则"，加载失败会让整个任务降级，截断至少还剩前半段。
     * 但截断等于永久丢掉后半段（且同一份文件每轮都少同一段，不会自愈），
     * 所以长技能的正确做法是主文件写短、细节放 references/ 让模型按需 read_file。
     */
    private final int bodyLimit;

    /** @weekly-report 或 /weekly-report；名字允许中文，不允许空白。 */
    private static final Pattern MENTION = Pattern.compile("[@/]([\\p{L}\\p{N}_-]+)");

    /**
     * 不可变快照，整表替换。
     *
     * 不用 LinkedHashMap.clear() + put 原地改：读方（catalogText / mentioned / match）不加锁，
     * 边清边装的那几十毫秒里会读到空表或半张表。构建新表后一次性换引用，读方永远看到完整快照。
     */
    private volatile Map<String, Skill> skills = Map.of();
    private final Path root;
    /**
     * 技能正文的"档位"，取自 agent.ppt-mode（tool 时为空 = 走原路径）。
     *
     * <p>为什么借 ppt-mode 这一个字段：tool / model 两条路线必须同时切换
     * "给不给 generate_pptx" 和 "技能里写的是调工具还是自己写代码"。
     * 拆成两个配置项，用户极容易只改一个，于是模型手里没工具、脚本里却写着"必须调工具"，
     * 直接卡死。一个字段两处生效，就不存在半开状态。
     *
     * <p>文件命名 SKILL.&lt;档位&gt;.md，只有放了对应文件的技能才受影响，其余技能零改动。
     */
    private final String variant;
    /**
     * true = 跳过变体和 SKILL.local.md，强制用上游原生 SKILL.md。
     *
     * <p>用途是做对照实验：原生正文是写给"环境里有 generate_pptx"的场景的，
     * 在 ppt-mode=model（该工具已摘除）下跑，正好看出模型遇到"规则和工具不一致"时
     * 是死磕一个不存在的工具，还是自己绕过去。这个结论决定了 SKILL.model.md 变体到底值不值。
     */
    private final boolean onlyOriginal;

    public SkillRegistry(AgentProperties props) {
        this.root = Paths.get(props.skillsRoot()).toAbsolutePath().normalize();
        this.bodyLimit = props.skillBodyLimit();
        // 不配 skill-variant 时保持原样：档位只由 ppt-mode 推导，一行不动
        String forced = props.skillVariant();
        if (forced == null || forced.isBlank() || "auto".equals(forced)) {
            this.variant = "model".equals(props.pptMode()) ? "model" : "";
            this.onlyOriginal = false;
        } else if ("none".equals(forced) || "original".equals(forced) || "native".equals(forced)) {
            this.variant = "";
            this.onlyOriginal = true;
        } else {
            this.variant = forced;
            this.onlyOriginal = false;
        }
        reload();
    }

    /** 支持运行期重扫（改完 SKILL.md 不用重启进程）。下一个 /api/agent/run 请求即可见效。 */
    public synchronized void reload() {
        Map<String, Skill> next = new LinkedHashMap<>();
        if (!Files.isDirectory(root)) {
            skills = Collections.unmodifiableMap(next);
            log.warn("skills-root 不存在，技能层空转：{}", root);
            return;
        }
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory).sorted().forEach(d -> loadDir(d, next));
        } catch (IOException e) {
            log.error("扫描 skills-root 失败：{}", e.getMessage());
        }
        // Collections.unmodifiableMap 而不是 Map.copyOf：后者不保证顺序，catalogText 的顺序会乱。
        skills = Collections.unmodifiableMap(next);
        log.info("已加载技能 {} 个：{}", skills.size(), skills.keySet());
    }

    private void loadDir(Path dir, Map<String, Skill> sink) {
        // 顺序即优先级：档位正文 > 本地适配版 > 上游原版
        Path variantFile = variant.isBlank() ? null : dir.resolve("SKILL." + variant + ".md");
        Path local = onlyOriginal ? null : dir.resolve("SKILL.local.md");
        Path upstream = dir.resolve("SKILL.md");
        Path md = pick(variantFile, local, upstream);
        if (md == null) return;
        try {
            Skill s = parse(md, dir.getFileName().toString());
            Skill previous = sink.put(s.name(), s);
            if (previous != null) log.warn("技能重名被覆盖：{}", s.name());
            // 只在走了变体正文时打一行：开关是否生效，看这条日志即可，不用去翻请求轨迹
            if (variantFile != null && md.equals(variantFile)) {
                log.info("技能 {} 使用变体正文 {}", s.name(), md.getFileName());
            }
            // 对照实验的标志行：看到它就知道本地适配版和变体都被跳过了
            if (onlyOriginal && md.equals(upstream)) {
                log.info("技能 {} 强制使用原生正文 {}（已跳过变体与本地适配版）", s.name(), md.getFileName());
            }
        } catch (Exception e) {
            log.warn("技能解析失败 {}：{}", md, e.getMessage());
        }
    }

    private static Path pick(Path... candidates) {
        for (Path p : candidates) {
            if (p != null && Files.isRegularFile(p)) return p;
        }
        return null;
    }

    // ---------------- 查询 ----------------

    public List<Skill> all() {
        return List.copyOf(skills.values());
    }

    /** 已加载技能名，按目录序。管理接口和日志用。 */
    public List<String> names() {
        return List.copyOf(skills.keySet());
    }

    public int count() {
        return skills.size();
    }

    /** skills-root 绝对路径，管理接口回显用。 */
    public String rootDir() {
        return root.toString();
    }

    public Optional<Skill> byName(String name) {
        return Optional.ofNullable(skills.get(name));
    }

    /** 给 system prompt 用的目录：只有名字和一句话，几十 token。 */
    public String catalogText() {
        if (skills.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n可用技能（判断需要时调用 load_skill 获取完整规则，不要凭名字猜内容）：\n");
        for (Skill s : skills.values()) {
            sb.append("- ").append(s.name()).append("：").append(truncate(s.description(), DESC_LIMIT)).append('\n');
        }
        return sb.toString();
    }

    /**
     * 显式点名：prompt 里出现 {@code @技能名} 或 {@code /技能名}（token 必须与技能名完全一致）。
     * 这是唯一"用户说了就一定生效"的通道，不受 skill-routing 和触发词影响。
     */
    public List<Skill> mentioned(String prompt) {
        if (prompt == null || prompt.isBlank() || skills.isEmpty()) return List.of();
        List<Skill> out = new ArrayList<>();
        Matcher m = MENTION.matcher(prompt);
        while (m.find()) {
            Skill s = skills.get(m.group(1));
            if (s != null && !out.contains(s)) out.add(s);   // 拼错的名字静默忽略，不报错
        }
        return out;
    }

    /**
     * 【可选旁路，默认不走】触发词命中即预加载。
     *
     * 这不是通用 agent 的做法——通用方案里"该不该用技能"由模型判断。
     * 仅当 agent.skill-routing=auto 时被 AgentRunner 调用，
     * 用途是给不具备稳定工具选择能力的弱模型兜底，属于本地适配层。
     */
    public List<Skill> match(String prompt) {
        if (prompt == null || prompt.isBlank() || skills.isEmpty()) return List.of();
        String p = prompt.toLowerCase();
        List<Map.Entry<Skill, Integer>> hits = new ArrayList<>();
        for (Skill s : skills.values()) {
            int n = 0;
            for (String t : s.triggers()) {
                if (!t.isBlank() && p.contains(t.toLowerCase())) n++;
            }
            if (n > 0) hits.add(Map.entry(s, n));
        }
        hits.sort((a, b) -> b.getValue() - a.getValue());
        return hits.stream().limit(MAX_PRELOAD).map(Map.Entry::getKey).toList();
    }

    // ---------------- 解析 ----------------

    private Skill parse(Path md, String fallbackName) throws IOException {
        String raw = Files.readString(md, StandardCharsets.UTF_8);
        Map<String, String> fm = new LinkedHashMap<>();
        String body = raw.strip();

        if (raw.startsWith("---")) {
            int end = raw.indexOf("\n---", 3);
            if (end > 0) {
                String head = raw.substring(3, end);
                body = raw.substring(end + 4).strip();
                for (String line : head.split("\n")) {
                    String s = line.strip();
                    if (s.isEmpty() || s.startsWith("#")) continue;
                    int i = s.indexOf(':');
                    if (i <= 0) continue;
                    fm.put(s.substring(0, i).strip().toLowerCase(), unquote(s.substring(i + 1).strip()));
                }
            }
        }

        String name = fm.getOrDefault("name", fallbackName).strip();
        String desc = fm.getOrDefault("description", "").strip();
        if (desc.isBlank()) {
            desc = body.lines().findFirst().orElse(name);
        }
        List<String> triggers = parseList(fm.get("triggers"));

        if (body.length() > bodyLimit) {
            body = body.substring(0, bodyLimit) + "\n\n...[技能正文超过 " + bodyLimit
                    + " 字符已截断。详细内容应放在 references/ 下，用 read_file 按需读取]";
        }
        if (body.isBlank()) {
            body = "（该技能没有正文，只有元数据）";
        }
        return new Skill(name, desc, triggers, body, md.getParent().toAbsolutePath().toString(),
                md.getFileName().toString());
    }

    /** triggers 支持 `[周报, weekly report]` 与 `周报, 周报格式` 两种写法。 */
    private static List<String> parseList(String v) {
        if (v == null || v.isBlank()) return List.of();
        String s = v.strip();
        if (s.startsWith("[")) s = s.substring(1);
        if (s.endsWith("]")) s = s.substring(0, s.length() - 1);
        List<String> out = new ArrayList<>();
        for (String part : s.split(",")) {
            String t = unquote(part.strip());
            if (!t.isBlank()) out.add(t);
        }
        return out;
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
