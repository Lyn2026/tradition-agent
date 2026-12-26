package local.tradition.tools;

import local.tradition.tool.AgentTool;
import local.tradition.tool.ToolParam;
import local.tradition.tool.ToolSideEffect;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 无副作用工具示例：模型需要"现在几点/今天几号"时必须走这里，避免自己编日期。
 */
@Component
public class SystemTools {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String[] WEEK = {"周一", "周二", "周三", "周四", "周五", "周六", "周日"};

    @AgentTool(name = "now", sideEffect = ToolSideEffect.NONE, description = "获取本机当前日期、时间和星期。涉及相对时间（今天、明天、上周）时必须先调用。")
    public String now() {
        LocalDateTime t = LocalDateTime.now();
        return t.format(FMT) + " " + WEEK[t.getDayOfWeek().getValue() - 1];
    }

    @AgentTool(name = "char_count",
            sideEffect = ToolSideEffect.NONE,
            description = "统计一段文本的字符数（含空格）与行数，用于校验写入内容长度。")
    public String charCount(@ToolParam("待统计的文本") String text) {
        String t = text == null ? "" : text;
        long lines = t.isEmpty() ? 0 : t.lines().count();
        return "字符数=" + t.length() + "，行数=" + lines;
    }
}
