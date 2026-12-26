package local.tradition.agent;

import local.tradition.util.Texts;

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

        /**
         * 工具步骤。11 个位置参数里有 5 个永远是 0/null，直接在调用点写就是每次都在重复
         * ——以前 3 个调用点各抄一遍，抄错一次就是"工具耗时显示成 0"。
         *
         * @param argsJson 工具参数；续跑时日志没存参数，传 null 即可
         */
        public static TraceStep tool(int turn, String name, String argsJson, String output, long costMs, String source) {
            String out = output == null ? "" : output;
            return new TraceStep(turn, "tool", name, Texts.preview(argsJson), Texts.preview(out),
                    costMs, source, out.length(), 0, 0, 0);
        }

        /** 技能步骤。step=0 表示"模型还没开始就发生的动作"。 */
        public static TraceStep skill(String name, String reason, String body) {
            String b = body == null ? "" : body;
            return new TraceStep(0, "skill", name, reason, Texts.preview(b), 0L, null, b.length(), 0, 0, 0);
        }
    }
}
