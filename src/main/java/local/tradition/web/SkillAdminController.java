package local.tradition.web;

import local.tradition.skill.Skill;
import local.tradition.skill.SkillRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 技能管理：改完 skills/xxx/SKILL.md 后调一次 reload，不用重启进程。
 *
 * 生效时机：AgentRunner 在每次 /api/agent/run 开头重拼 system，
 * 所以 reload 之后"下一条消息"就能看到新技能，正在跑的那一轮不受影响。
 */
@RestController
@RequestMapping("/api/skill")
public class SkillAdminController {

    private final SkillRegistry skills;

    public SkillAdminController(SkillRegistry skills) {
        this.skills = skills;
    }

    /** 重扫 skills-root。curl -X POST localhost:8088/api/skill/reload */
    @PostMapping("/reload")
    public Map<String, Object> reload() {
        skills.reload();
        return Map.of(
                "ok", true,
                "count", skills.count(),
                "skills", skills.names(),
                "root", skills.rootDir());
    }

    /** 看当前内存里到底装了什么（正文只回长度，不把 8000 字倒出来）。 */
    @GetMapping("/list")
    public Map<String, Object> list() {
        List<Map<String, Object>> items = skills.all().stream()
                .map(s -> Map.<String, Object>of(
                        "name", s.name(),
                        "description", s.description(),
                        "triggers", s.triggers(),
                        "bodyChars", s.body().length(),
                        "source", s.source(),
                        "dir", s.dir()))
                .toList();
        return Map.of(
                "count", skills.count(),
                "root", skills.rootDir(),
                "skills", items);
    }
}
