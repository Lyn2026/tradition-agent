package local.tradition.agent;

/**
 * 一次运行内的上下文传递。工具方法签名只应该描述"业务入参"，
 * session 这类基础设施信息不该出现在 JSON Schema 里给模型看，所以走 ThreadLocal。
 *
 * 注意：AgentRunner 在 finally 里必须 clear，否则线程池复用会串会话。
 */
public final class RunContext {

    private static final ThreadLocal<String> SESSION = new ThreadLocal<>();

    private RunContext() {
    }

    public static void setSession(String sessionId) {
        SESSION.set(sessionId == null || sessionId.isBlank() ? "anonymous" : sessionId);
    }

    public static String session() {
        String s = SESSION.get();
        return s == null ? "anonymous" : s;
    }

    public static void clear() {
        SESSION.remove();
    }
}
