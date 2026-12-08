package ltm.lb.balancer.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import ltm.lb.common.util.Clock;

/**
 * One line per request and per closed tunnel (ARCHITECTURE §13).
 *
 * <p>The line is built on the request thread, but publishing it to the {@code java.util.logging} handlers (console + file,
 * both synchronized and flushing per record) happens on one background writer thread. The request thread therefore never
 * blocks on console/file I/O or on the handler monitors (which would pin a virtual thread). The writer keeps FIFO order and
 * never drops a line (a full queue makes the producer wait instead).
 *
 * <p>Shutdown: {@link #shutdownShared(long)} (called from the application's shutdown hook) drains the queue and stops the
 * writer; any line logged afterwards is written synchronously by the caller. When {@link #publishTo(Handler...)} was called,
 * lines go straight to those handlers instead of through the logger tree, so the JUL {@code LogManager} shutdown hook (which
 * runs concurrently and removes the root handlers) cannot make the last lines disappear.
 */
public final class AccessLog {
    private static final Logger LOG = Logger.getLogger("ltm.lb.access");
    private static final int QUEUE_CAPACITY = 100_000;
    private static volatile AsyncWriter<LogRecord> shared;
    private static volatile Handler[] targets;

    private final boolean enabled;
    private final AsyncWriter<LogRecord> writer;

    public AccessLog(boolean enabled) {
        this(enabled, enabled ? sharedWriter() : null);
    }

    /** For tests: publish through a specific writer. */
    public AccessLog(boolean enabled, AsyncWriter<LogRecord> writer) {
        this.enabled = enabled;
        this.writer = writer;
    }

    private static AsyncWriter<LogRecord> sharedWriter() {
        AsyncWriter<LogRecord> w = shared;
        if (w == null) {
            synchronized (AccessLog.class) {
                w = shared;
                if (w == null) {
                    w = new AsyncWriter<>("access-log-writer", QUEUE_CAPACITY, AccessLog::publishShared);
                    shared = w;
                }
            }
        }
        return w;
    }

    /**
     * Publish access lines directly to these handlers (instead of {@code Logger.log}, whose root handlers the JUL shutdown
     * hook removes and closes). The caller keeps them open until its own shutdown hook has called {@link #shutdownShared}.
     */
    public static void publishTo(Handler... handlers) {
        targets = handlers.length == 0 ? null : handlers.clone();
    }

    private static void publishShared(LogRecord r) {
        Handler[] hs = targets;
        if (hs == null) {
            LOG.log(r);
            return;
        }
        Throwable first = null;
        for (Handler h : hs) {
            try {
                h.publish(r);
            } catch (Throwable t) { // one failing handler must not hide the line from the others
                if (first == null) {
                    first = t;
                }
            }
        }
        if (first instanceof Error e) {
            throw e;
        }
        if (first instanceof RuntimeException e) {
            throw e;
        }
    }

    /**
     * Wait until every access line submitted so far has been handed to the log handlers.
     *
     * @return true when drained within the timeout (also when no access line was ever logged)
     */
    public static boolean flushShared(long timeoutMs) {
        AsyncWriter<LogRecord> w = shared;
        return w == null || w.flush(timeoutMs);
    }

    /**
     * Drain the shared writer and stop it; lines logged afterwards are written synchronously by the logging thread.
     *
     * @return true when every line queued before the call was written within the timeout
     */
    public static boolean shutdownShared(long timeoutMs) {
        AsyncWriter<LogRecord> w = shared;
        return w == null || w.close(timeoutMs);
    }

    public void request(String rid, String ip, String requestLine, String backend, int status, long bytes, long ms, int attempts) {
        if (!enabled || !LOG.isLoggable(Level.INFO)) {
            return;
        }
        submit(Clock.SYSTEM.isoNow() + " rid=" + rid + " ip=" + ip + " \"" + requestLine + "\" backend=" + (backend == null ? "-" : backend)
                + " status=" + status + " bytes=" + bytes + " ms=" + ms + " attempts=" + attempts);
    }

    public void tunnel(String rid, String backend, long durationMs, long up, long down, String reason) {
        if (!enabled || !LOG.isLoggable(Level.INFO)) {
            return;
        }
        submit(Clock.SYSTEM.isoNow() + " tunnel closed rid=" + rid + " backend=" + backend + " duration=" + durationMs + "ms up="
                + up + "B down=" + down + "B reason=" + reason);
    }

    private void submit(String line) {
        LogRecord r = new LogRecord(Level.INFO, line); // timestamp taken here, on the request thread
        r.setLoggerName(LOG.getName());
        writer.submit(r);
    }

    /**
     * Single-consumer FIFO writer on a daemon platform thread.
     *
     * <ul>
     * <li>{@link #submit} parks (no monitor) only while the bounded queue is full, so nothing is dropped while the writer runs.
     * <li>The writer catches every {@link Throwable} (sink failures are reported on stderr and counted) and never dies.
     * <li>Should the writer thread nevertheless be dead, producers do not wait for it: they write inline (after draining what is
     * queued, so order is kept).
     * <li>After {@link #close} the writer is stopped and late lines are written inline by the producer.
     * </ul>
     * All sink calls are serialized by {@code sinkLock} (a {@link ReentrantLock}, not a monitor).
     */
    public static final class AsyncWriter<T> {
        private static final int BATCH = 1024;
        private static final long OFFER_WAIT_MS = 50;

        private final LinkedBlockingQueue<T> queue;
        private final Consumer<T> sink;
        private final AtomicLong submitted = new AtomicLong();
        private final AtomicLong written = new AtomicLong();
        private final AtomicLong inline = new AtomicLong();
        private final AtomicLong failed = new AtomicLong();
        /** Producers between "checked {@link #stopped}" and "item is in the queue" (Dekker handshake with {@link #close}). */
        private final AtomicInteger entering = new AtomicInteger();
        private final ReentrantLock sinkLock = new ReentrantLock();
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition progress = lock.newCondition();
        /** Released once {@link #close} has written everything queued before it; late inline writers wait for it. */
        private final CountDownLatch drained = new CountDownLatch(1);
        private final Thread thread;
        /** Set by {@link #close}: new lines bypass the queue. */
        private volatile boolean stopped;
        /** Set by {@link #close} once no producer can enqueue any more: the writer thread may exit. */
        private volatile boolean exit;
        private volatile long closeTimeoutMs = 5000;

        public AsyncWriter(String threadName, int capacity, Consumer<T> sink) {
            this(capacity, sink, Thread.ofPlatform().name(threadName).daemon(true).factory());
        }

        /** The factory must return an unstarted thread that runs the given task (tests pass one that does not). */
        public AsyncWriter(int capacity, Consumer<T> sink, ThreadFactory factory) {
            this.queue = new LinkedBlockingQueue<>(capacity);
            this.sink = sink;
            this.thread = factory.newThread(this::loop);
            this.thread.start();
        }

        public void submit(T item) {
            entering.incrementAndGet();
            try {
                if (!stopped && enqueue(item)) {
                    return;
                }
            } finally {
                entering.decrementAndGet();
            }
            writeInline(item);
        }

        /** @return false when the writer is dead (item not queued) or the writer was stopped meanwhile */
        private boolean enqueue(T item) {
            if (!thread.isAlive()) {
                return false;
            }
            if (queue.offer(item)) {
                submitted.incrementAndGet();
                return true;
            }
            boolean interrupted = false;
            try {
                while (true) {
                    try {
                        if (queue.offer(item, OFFER_WAIT_MS, TimeUnit.MILLISECONDS)) {
                            submitted.incrementAndGet();
                            return true;
                        }
                    } catch (InterruptedException e) {
                        interrupted = true; // keep the line; restore the flag afterwards
                    }
                    if (!thread.isAlive()) {
                        return false; // nobody will ever make room: write inline instead of waiting forever
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void writeInline(T item) {
            inline.incrementAndGet();
            if (stopped) {
                // let close() finish the lines queued before it first, so they stay ahead of this one
                awaitDrained();
            }
            sinkLock.lock();
            try {
                drainLocked(); // a dead writer may have left lines in the queue: they go first
                deliver(item);
            } finally {
                sinkLock.unlock();
            }
        }

        private void awaitDrained() {
            boolean interrupted = false;
            try {
                while (true) {
                    try {
                        drained.await(closeTimeoutMs, TimeUnit.MILLISECONDS);
                        return;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        /** Items queued but not yet handed to the sink. */
        public long pending() {
            return Math.max(0, submitted.get() - written.get());
        }

        /** Lines written by the producer itself (writer stopped or dead). */
        public long inlineWrites() {
            return inline.get();
        }

        /** Lines whose sink call threw (reported on stderr). */
        public long failures() {
            return failed.get();
        }

        public boolean writerAlive() {
            return thread.isAlive();
        }

        /** Wait until everything submitted before this call has reached the sink. */
        public boolean flush(long timeoutMs) {
            long target = submitted.get();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            lock.lock();
            try {
                while (written.get() < target) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        return false;
                    }
                    if (!thread.isAlive()) {
                        break;
                    }
                    progress.awaitNanos(Math.min(left, TimeUnit.MILLISECONDS.toNanos(50)));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
            if (written.get() < target && !thread.isAlive()) {
                drainInline(); // dead writer: write what it left behind ourselves
            }
            return written.get() >= target;
        }

        /**
         * Drain everything queued, stop the writer thread and switch to inline writes (no line submitted later is lost).
         *
         * @return true when everything queued before the call was written
         */
        public boolean close(long timeoutMs) {
            closeTimeoutMs = Math.max(1, timeoutMs);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            stopped = true; // from now on producers write inline (after `drained`)
            // producers that saw stopped == false finish enqueueing (the writer still runs, so a full queue drains)
            while (entering.get() > 0 && System.nanoTime() < deadline) {
                LockSupport.parkNanos(100_000);
            }
            flush(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            exit = true;
            thread.interrupt();
            try {
                thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            boolean ok = drainInline();
            drained.countDown();
            return ok && queue.isEmpty();
        }

        private boolean drainInline() {
            try {
                if (!sinkLock.tryLock(closeTimeoutMs, TimeUnit.MILLISECONDS)) {
                    return false; // the writer is stuck inside a handler
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            try {
                drainLocked();
                return true;
            } finally {
                sinkLock.unlock();
            }
        }

        /** Caller holds sinkLock. */
        private void drainLocked() {
            List<T> rest = new ArrayList<>();
            while (queue.drainTo(rest, BATCH) > 0) {
                publish(rest);
                rest.clear();
            }
        }

        private void loop() {
            List<T> batch = new ArrayList<>(BATCH);
            while (true) {
                try {
                    T first = queue.poll(100, TimeUnit.MILLISECONDS);
                    if (first == null) {
                        if (exit) {
                            return;
                        }
                        continue;
                    }
                    sinkLock.lock();
                    try {
                        batch.add(first);
                        queue.drainTo(batch, BATCH - 1);
                        publish(batch);
                    } finally {
                        batch.clear();
                        sinkLock.unlock();
                    }
                } catch (InterruptedException e) {
                    if (exit) {
                        return; // close() writes whatever is left
                    }
                } catch (Throwable t) { // never let the writer die (OOM, StackOverflowError, ...)
                    report(t);
                }
            }
        }

        /** Caller holds sinkLock. */
        private void publish(List<T> batch) {
            if (batch.isEmpty()) {
                return;
            }
            try {
                for (T item : batch) {
                    deliver(item);
                }
            } finally {
                written.addAndGet(batch.size());
                lock.lock();
                try {
                    progress.signalAll();
                } finally {
                    lock.unlock();
                }
            }
        }

        private void deliver(T item) {
            try {
                sink.accept(item);
            } catch (Throwable t) {
                failed.incrementAndGet();
                report(t);
            }
        }

        private static void report(Throwable t) {
            try {
                System.err.println("access log writer: " + t);
            } catch (Throwable ignored) {
                // nothing else to do
            }
        }
    }
}
