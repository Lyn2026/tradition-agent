package local.tradition.run;

public final class CancellationToken {

    private volatile boolean cancelled;
    private volatile String reason = "";

    /** 幂等：重复 cancel 只保留第一个原因（第一个原因才是真因，后面多是级联超时）。 */
    public void cancel(String reason) {
        if (this.cancelled) {
            return;
        }
        this.reason = reason == null ? "" : reason;
        this.cancelled = true;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public String reason() {
        return reason;
    }

    /** 不需要取消的同步调用方（EvalMain、内部递归）用它，省掉到处判 null。 */
    public static CancellationToken none() {
        return new CancellationToken();
    }
}