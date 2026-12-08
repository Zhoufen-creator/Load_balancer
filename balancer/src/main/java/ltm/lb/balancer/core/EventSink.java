package ltm.lb.balancer.core;

import java.util.Map;

/** Receives dashboard events (API.md §3.3 event). */
@FunctionalInterface
public interface EventSink {
    void emit(String level, String kind, String backendId, String message, Map<String, Object> data);

    EventSink NONE = (l, k, b, m, d) -> { };
}
