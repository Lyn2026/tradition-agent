package local.tradition.run;

import java.util.Map;

public record RunEvent(int seq, String type, long ts, Map<String, Object> data) {
     public static final String RUN_START   = "RUN_START";
     public static final String SKILL       = "SKILL";
     public static final String CHAT_RESULT = "CHAT_RESULT";
     public static final String TOOL_RESULT = "TOOL_RESULT";
     public static final String RUN_END     = "RUN_END";
     public static final String APPROVAL_PENDING = "APPROVAL_PENDING";
     public static final String APPROVAL_RESULT  = "APPROVAL_RESULT";
 }