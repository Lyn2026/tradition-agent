package local.tradition.run;

import local.tradition.tool.ToolSideEffect;
import local.tradition.util.Texts;

public class ApprovalGate {

    /** 拒绝文案里的参数摘要长度。比 trace 的 400 短，因为这段要进模型上下文。 */
    private static final int ARGS_PREVIEW = 120;

    public enum Decision { ALLOW, NEED_APPROVAL, DENY }

    /**
     * @param mode off（全放行）/ ask（>=WRITE 要批）/ deny（>=WRITE 全拒）
     * @param se   工具风险等级；null（工具不存在）按 DENY
     */
    public Decision check(String mode, ToolSideEffect se) {
        if (se == null) return Decision.DENY;                       // 未知工具连执行都不该执行
        if ("off".equals(mode)) return Decision.ALLOW;
        boolean risky = se.rank() >= ToolSideEffect.WRITE.rank();
        if (!risky) return Decision.ALLOW;
        return "deny".equals(mode) ? Decision.DENY : Decision.NEED_APPROVAL;
    }

    /**
     * 给模型看的拒绝文案。必须写清四件事，否则模型会原地重试同一次调用：
     * ①哪个工具 ②什么参数被拒 ③为什么 ④别重复同样的调用，换方案。
     *
     * <p>没有原因时整段"原因"都不出现：写成"原因 "会让模型以为理由被截断了，进而重试。
     */
    public static String rejectMessage(String tool, String argsJson, String note) {
        return "已拒绝：工具 " + tool + " 的这次调用（参数 " + Texts.preview(argsJson, ARGS_PREVIEW) + "）被人工拒绝"
                + (note == null || note.isBlank() ? "" : "，原因：" + note)
                + "。不要重试相同的调用，请改用其他方案或直接向用户说明。";
    }
}