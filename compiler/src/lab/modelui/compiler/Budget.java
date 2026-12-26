package lab.modelui.compiler;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Cooperative cancellation and admission control. One budget per build. */
public final class Budget {
    private final AtomicBoolean cancelled=new AtomicBoolean();
    private final long start=System.nanoTime(), timeout;
    public final long bytes;
    public Budget(Duration duration,long bytes) {
        timeout=duration.toNanos();
        Data.require(timeout>0 && bytes>=16L<<20,"Invalid duration or memory budget");
        this.bytes=bytes;
    }
    public void cancel() { cancelled.set(true); }
    public void check() {
        if(cancelled.get() || Thread.currentThread().isInterrupted()) throw new CancellationException("Build cancelled");
        if(System.nanoTime()-start>=timeout) throw new CancellationException("Build timed out");
    }
    public void check(long estimate) {
        check();
        Data.require(estimate>=0 && estimate<=bytes,"Estimated working set exceeds budget: "+estimate);
    }
}
