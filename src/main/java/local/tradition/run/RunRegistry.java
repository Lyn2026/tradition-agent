package local.tradition.run;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public final class RunRegistry {

    private final Map<String, CancellationToken> tokens = new ConcurrentHashMap<>();

    public CancellationToken register(String runId) {
        CancellationToken t = new CancellationToken();
        // putIfAbsent 语义：撞号时不动 map，避免"抛了异常但旧 token 已被顶掉"
        if (tokens.putIfAbsent(runId, t) != null) {
            throw new IllegalStateException("runId 重复：" + runId + "（换一个 id，或只用服务端生成的）");
        }
        return t;
    }

    public CancellationToken get(String runId) {
        return tokens.get(runId);
    }

    /** run 结束（正常/取消/异常）必须移除，否则常驻进程的 map 随请求数无限增长。 */
    public void remove(String runId) {
        tokens.remove(runId);
    }
}