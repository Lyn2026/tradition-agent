package local.tradition.agent;

import java.util.List;

/**
 * 一次 Agent 运行的完整结果，含可观测性轨迹（每一步模型/工具调用的耗时与入参出参）。
 *
 * finishReason 说明这次是怎么结束的：
 *   ANSWER       模型正常给出最终回答
 *   MAX_STEPS    撞到轮数上限
 *   TIME_BUDGET  撞到墙钟预算
 *   TOKEN_BUDGET 撞到 token 预算
 * finished 只是 finishReason == ANSWER 的便利字段，别用它反推"跑了几轮"。
 */
public record AgentResult(
        String answer,
        boolean finished,
        String finishReason,
        int turns,
        List<TraceStep> steps,
        int promptTokens,
        int completionTokens,
        int reasoningTokens,
        long latencyMs
) {

    /**
     * kind: "model" | "tool" | "skill"
     *
     * source 只对 kind=tool 有意义，标明这个工具从哪来：
     *   "local"      本地 @AgentTool（Spring bean 上的反射调用）
     *   "mcp:demo"   来自名为 demo 的 MCP server（跨进程）
     *   null         不适用（model / skill 步骤）
     *
     * 为什么不复用 kind：close() 熔断兜底靠 "tool".equals(kind) 筛工具结果，
     * 把 MCP 调用标成 kind="mcp" 会让它从兜底文案里消失。
     */
//    public record TraceStep(
//            int step,
//            String kind,
//            String name,
//            String input,
//            String output,
//            long latencyMs,
//            String source
//    ) {
//        /** 不需要来源的步骤（model / skill）用这个，source 留 null。 */
//        public TraceStep(int step, String kind, String name, String input, String output, long latencyMs) {
//            this(step, kind, name, input, output, latencyMs, null);
//        }
//    }

    public record TraceStep(
            int step, String kind, String name,
            String input, String output, long latencyMs, String source,
            int outputChars, int promptTokens, int completionTokens,
            int reasoningTokens){
        public TraceStep(int step, String kind, String name, String input, String output, long latencyMs) {
            this(step, kind, name, input, output, latencyMs, null,0,0,0,0);
        }
    }
}
