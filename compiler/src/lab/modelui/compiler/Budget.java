package lab.modelui.compiler;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Cooperative cancellation and admission control. One budget per build. */
public final class Budget {
    private final AtomicBoolean cancelled;
    private static final ThreadLocal<Budget> ACTIVE=new ThreadLocal<>();
    public final class Scope implements AutoCloseable {
        private final Budget previous=ACTIVE.get();
        private Scope() { ACTIVE.set(Budget.this); }
        @Override public void close() {
            if(previous==null) ACTIVE.remove(); else ACTIVE.set(previous);
        }
    }
    public Scope enter() { return new Scope(); }
    public static void poll() {
        var b=ACTIVE.get();
        if(b!=null) b.check();
        else if(Thread.currentThread().isInterrupted()) throw new CancellationException("Interrupted");
    }
    private Budget(Budget parent,long bytes) {
        this.cancelled=parent.cancelled; this.bytes=bytes;
        this.start=parent.start; this.timeout=parent.timeout;
    }
    public Budget worker(int jobs) { return new Budget(this,bytes/jobs); }
    public long remaining() { check(); return Math.max(1,timeout-(System.nanoTime()-start)); }
    private final long start, timeout;
    public final long bytes;
    public Budget(Duration duration,long bytes) {
        start=System.nanoTime();
        cancelled=new AtomicBoolean();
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
