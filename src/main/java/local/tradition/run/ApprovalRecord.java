package local.tradition.run;

import local.tradition.tool.ToolSideEffect;

public record ApprovalRecord(String approvalId, int turn, int callIndex, String tool, String arguments,
                             ToolSideEffect sideEffect, String reason,
                             String decision, String by, String note) {

    public static final String APPROVED = "APPROVED";
    public static final String REJECTED = "REJECTED";

    /** (turn, callIndex) 是许可证坐标；做成字符串键便于塞 Map 与日志。 */
    public static String key(int turn, int callIndex) {
        return turn + ":" + callIndex;
    }

    public boolean pending() {
        return decision == null;
    }

    public boolean approved() {
        return APPROVED.equals(decision);
    }

    public boolean rejected() {
        return REJECTED.equals(decision);
    }
}

