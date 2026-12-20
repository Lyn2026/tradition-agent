package local.tradition.skill;

import java.util.List;

/**
 * 一个技能 = 一个目录下的一份 SKILL.md（只读知识包）。
 *
 * @param name        frontmatter 的 name，缺省用目录名
 * @param description 给模型看的一句能力说明，决定它会不会 load
 * @param triggers    确定性触发词，命中就预加载（3B 主动调工具不可靠，靠这个兜底）
 * @param body        正文，load 时注入
 * @param dir         目录绝对路径，供模型用 read_file 读同目录的素材
 * @param source      SKILL.local.md / SKILL.md
 */
public record Skill(
        String name,
        String description,
        List<String> triggers,
        String body,
        String dir,
        String source
) {
}
