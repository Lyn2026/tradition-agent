package local.tradition.skill;

import local.tradition.agent.RunContext;
import local.tradition.tool.AgentTool;
import local.tradition.tool.ToolParam;
import local.tradition.tool.ToolSideEffect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 技能层暴露给模型的两个工具。
 *
 * 为什么要做"本会话已加载"去重：技能正文一旦进了 messages，后续每一轮都会随完整历史重发一次。
 * 3B 很容易在第二轮又调一遍 load_skill，等于把同一份 3KB 文本复制进上下文，token 直接翻倍。
 */
@Component
public class SkillTools {

    private static final Logger log = LoggerFactory.getLogger(SkillTools.class);

    /** 单会话最多加载几个技能，超出就拒绝——上下文只有 32K，不是无限口袋。 */
    private static final int MAX_LOADED_PER_SESSION = 3;

    private final SkillRegistry registry;
    private final Map<String, Set<String>> loadedBySession = new ConcurrentHashMap<>();

    public SkillTools(SkillRegistry registry) {
        this.registry = registry;
    }

    @AgentTool(name = "list_skills",
            sideEffect = ToolSideEffect.READ,
            description = "列出当前可用的技能（名称 + 一句话说明）。当任务涉及特定格式、行业规范或固定流程时，先调用它看看有没有对应技能。")
    public String listSkills() {
        if (registry.all().isEmpty()) {
            return "当前没有安装任何技能。";
        }
        StringBuilder sb = new StringBuilder("可用技能：\n");
        for (Skill s : registry.all()) {
            sb.append("- ").append(s.name()).append("：").append(s.description());
            if (!s.triggers().isEmpty()) {
                sb.append("（触发词：").append(String.join("/", s.triggers())).append("）");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    @AgentTool(name = "load_skill",
            sideEffect = ToolSideEffect.READ,
            description = "按名称加载一个技能的完整规则，加载后必须严格按其中的格式与步骤执行。同一技能不要重复加载。")
    public String loadSkill(@ToolParam("技能名称，必须来自 list_skills 的输出") String name) {
        if (name == null || name.isBlank()) {
            return "ERROR: name 不能为空，先用 list_skills 查看可用技能。";
        }
        Skill s = registry.byName(name.strip()).orElse(null);
        if (s == null) {
            return "ERROR: 没有名为 " + name + " 的技能。可用：" +
                    registry.all().stream().map(Skill::name).toList();
        }

        Set<String> loaded = loadedBySession.computeIfAbsent(RunContext.session(), k -> ConcurrentHashMap.newKeySet());
        if (!loaded.add(s.name())) {
            // 这条分支原本只回一句"已加载过"。实测它会在记录与上下文不同步时造成灾难：
            // 模型被告知"上面有规则"，实际什么也没有，于是退回最原始的行为（run_shell 瞎试）。
            // 所以这里必须给出自救路径——让模型能直接读文件，而不是相信一句空话。
            log.warn("load_skill 重复调用：{}（会话 {}），正文可能已不在上下文", s.name(), RunContext.session());
            return "技能 " + s.name() + " 本会话已加载过，规则应在上文。"
                    + "如果上文看不到完整规则，用 read_file 读取 " + s.dir().replace('\\', '/') + "/" + s.source()
                    + "，不要再次调用 load_skill。";
        }
        if (loaded.size() > MAX_LOADED_PER_SESSION) {
            loaded.remove(s.name());
            return "ERROR: 本会话已加载 " + MAX_LOADED_PER_SESSION + " 个技能，上下文预算不足，请只用已加载的技能完成任务。";
        }

        return "【技能 " + s.name() + "】规则如下（素材目录：" + s.dir() + "，可用 read_file 读取其中的文件）：\n\n"
                + s.body()
                + "\n\n【技能结束】请严格按上述规则完成任务，不要再调用 load_skill。";
    }

    /** 会话重置时一并清掉加载记录。 */
    public void forget(String sessionId) {
        loadedBySession.remove(sessionId == null || sessionId.isBlank() ? "anonymous" : sessionId);
    }
}
