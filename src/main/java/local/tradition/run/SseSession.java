package local.tradition.run;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class SseSession implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SseSession.class);

    /** 12 秒：见文件头注释的取值依据。改这个数就要同步改验收标准里的"取消检测时延"。 */
    public static final long HEARTBEAT_MS = 12_000L;

    /**
     * 全进程共用一个定时器线程即可：ping 只是往 socket 写几个字节，不阻塞。
     * 必须是守护线程 —— 普通线程会拖住 JVM 退出（8099 反复重启时尤其明显）。
     */
    private static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sse-heartbeat");
                t.setDaemon(true);
                return t;
            });

    private final String runId;
    private final SseEmitter emitter;
    private final CancellationToken token;

    /** SseEmitter.send 非线程安全：业务事件与心跳都必须先进这把锁。 */
    private final Object writeLock = new Object();

    /** 幂等关闭标志：complete 之后再 send 会抛 IllegalStateException，靠它提前拦住。 */
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** 最后一次成功写出的时间，只用于日志诊断"断开到底晚了多久才发现"。 */
    private final AtomicLong lastWriteMs = new AtomicLong(System.currentTimeMillis());

    private volatile ScheduledFuture<?> heartbeat;

    public SseSession(String runId, CancellationToken token, long timeoutMs) {
        this.runId = runId;
        this.token = token;
        this.emitter = new SseEmitter(timeoutMs <= 0 ? 0L : timeoutMs);

        // 正常结束：run 已经跑完了，这里只收尾，绝不能 cancel（否则会把"完成"记成"取消"）
        emitter.onCompletion(() -> finish("client-completion"));

        // 超时：客户端还在但长时间没消费（或网络半死）。先取消，再 complete 释放 async 请求
        emitter.onTimeout(() -> {
            token.cancel("sse-timeout");
            finish("client-timeout");
            emitter.complete();
        });

        // 出错：容器检测到连接不可用（客户端走了、代理掐断）
        emitter.onError(e -> {
            token.cancel("client-error");
            finish("client-error:" + e.getClass().getSimpleName());
        });

        // 心跳立刻起，不等第一条业务事件 —— 等就晚了，模型第一次思考那 40 秒正是盲区
        this.heartbeat = TIMER.scheduleAtFixedRate(this::ping, HEARTBEAT_MS, HEARTBEAT_MS, TimeUnit.MILLISECONDS);
    }

    public SseEmitter emitter() {
        return emitter;
    }

    /**
     * 业务事件（turn / tool / result）。
     * 失败即认为客户端已走：取消 run，并把异常吞掉（不能让推送失败把业务线程带崩）。
     */
    public void send(String event, Object data) {
        if (closed.get()) {
            return;
        }
        synchronized (writeLock) {
            if (closed.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
                lastWriteMs.set(System.currentTimeMillis());
            } catch (Exception e) {
                token.cancel("client-gone");
                finish("write-failed:" + e.getClass().getSimpleName());
            }
        }
    }

    /**
     * 心跳：故意发一条"没有内容"的注释。
     * 客户端 EventSource 不会触发 onmessage（注释行被忽略），服务端却能靠它探活。
     */
    private void ping() {
        if (closed.get()) {
            return;
        }
        synchronized (writeLock) {
            if (closed.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().comment("ping"));
                lastWriteMs.set(System.currentTimeMillis());
            } catch (Exception e) {
                // 这里就是"客户端悄悄断开"的唯一发现点
                token.cancel("client-gone");
                finish("heartbeat-failed:" + e.getClass().getSimpleName());
            }
        }
    }

    /**
     * 幂等收尾。注意只停心跳、不 complete —— complete 由调用方在 finally 里做，
     * 因为 complete 会把连接真正关掉，这个决定不该藏在日志方法里。
     */
    public void finish(String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledFuture<?> hb = this.heartbeat;
        if (hb != null) {
            hb.cancel(false);
        }
        long sinceLastWrite = System.currentTimeMillis() - lastWriteMs.get();
        // 这行日志就是"取消检测时延"的证据：它应该 ≤ 2 × HEARTBEAT_MS
        log.info("SSE 关闭 run={} reason={} 距上次成功写入 {}ms", runId, reason, sinceLastWrite);
    }

    @Override
    public void close() {
        finish("server-close");
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // 已经 complete / 连接已断，重复 complete 抛异常属正常
        }
    }
}