package ltm.lb.balancer.proxy;

import java.io.IOException;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import ltm.lb.common.util.Clock;

/**
 * Idle keep-alive sockets to backends, one LIFO deque per backend id (FR-35, D-006).
 * All state is guarded by one {@link ReentrantLock}; sockets are always closed after the lock is released (D-004).
 */
public final class BackendConnectionPool {
    public static final int MAX_IDLE_PER_BACKEND = 32;
    public static final long IDLE_TIMEOUT_MS = 30000;
    private static final long IDLE_TIMEOUT_NS = TimeUnit.MILLISECONDS.toNanos(IDLE_TIMEOUT_MS);

    private record Idle(Socket socket, long idleSinceNanos) {
    }

    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Deque<Idle>> idle = new HashMap<>();

    public BackendConnectionPool(Clock clock) {
        this.clock = clock;
    }

    /** Most recently released idle socket that is still open and not expired; stale ones met on the way are closed. */
    public Optional<Socket> acquire(String backendId) {
        while (true) {
            Idle e;
            lock.lock();
            try {
                Deque<Idle> d = idle.get(backendId);
                e = d == null ? null : d.pollFirst();
            } finally {
                lock.unlock();
            }
            if (e == null) {
                return Optional.empty();
            }
            if (!e.socket().isClosed() && !expired(e, clock.nanoTime())) {
                return Optional.of(e.socket());
            }
            closeQuietly(e.socket());
        }
    }

    /** Returns a socket to the pool; closes it instead when the backend already holds {@value #MAX_IDLE_PER_BACKEND}. */
    public void release(String backendId, Socket socket) {
        if (socket == null) {
            return;
        }
        if (socket.isClosed()) {
            return;
        }
        boolean kept;
        lock.lock();
        try {
            Deque<Idle> d = idle.computeIfAbsent(backendId, k -> new ArrayDeque<>());
            kept = d.size() < MAX_IDLE_PER_BACKEND;
            if (kept) {
                d.addFirst(new Idle(socket, clock.nanoTime()));
            }
        } finally {
            lock.unlock();
        }
        if (!kept) {
            closeQuietly(socket);
        }
    }

    /** Closes every idle socket older than {@value #IDLE_TIMEOUT_MS} ms (or already closed). */
    public void evictExpired() {
        List<Socket> doomed = new ArrayList<>();
        long now = clock.nanoTime();
        lock.lock();
        try {
            for (Iterator<Deque<Idle>> it = idle.values().iterator(); it.hasNext();) {
                Deque<Idle> d = it.next();
                d.removeIf(e -> {
                    boolean stale = e.socket().isClosed() || expired(e, now);
                    if (stale) {
                        doomed.add(e.socket());
                    }
                    return stale;
                });
                if (d.isEmpty()) {
                    it.remove();
                }
            }
        } finally {
            lock.unlock();
        }
        doomed.forEach(BackendConnectionPool::closeQuietly);
    }

    /** Closes every idle socket of one backend. */
    public void closeAll(String backendId) {
        Deque<Idle> d;
        lock.lock();
        try {
            d = idle.remove(backendId);
        } finally {
            lock.unlock();
        }
        if (d != null) {
            d.forEach(e -> closeQuietly(e.socket()));
        }
    }

    /** Closes every idle socket of every backend. */
    public void closeAll() {
        List<Deque<Idle>> all;
        lock.lock();
        try {
            all = new ArrayList<>(idle.values());
            idle.clear();
        } finally {
            lock.unlock();
        }
        all.forEach(d -> d.forEach(e -> closeQuietly(e.socket())));
    }

    /** Number of idle sockets currently held for a backend. */
    public int idleCount(String backendId) {
        lock.lock();
        try {
            Deque<Idle> d = idle.get(backendId);
            return d == null ? 0 : d.size();
        } finally {
            lock.unlock();
        }
    }

    private static boolean expired(Idle e, long now) {
        return now - e.idleSinceNanos() > IDLE_TIMEOUT_NS;
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // already broken
        }
    }
}
