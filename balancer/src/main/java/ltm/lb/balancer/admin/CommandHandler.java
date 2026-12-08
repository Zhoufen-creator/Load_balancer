package ltm.lb.balancer.admin;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.EventSink;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.strategy.LoadBalancingStrategy;
import ltm.lb.balancer.strategy.Strategies;

/** Validates and applies dashboard commands (API.md §3.4); returns the ack message. */
public final class CommandHandler {
    private static final Logger LOG = Logger.getLogger(CommandHandler.class.getName());

    private final BackendPool pool;
    private final RateLimiter rateLimiter;
    private final EventSink events;

    public CommandHandler(BackendPool pool, RateLimiter rateLimiter, EventSink events) {
        this.pool = pool;
        this.rateLimiter = rateLimiter;
        this.events = events;
    }

    private static final class CommandError extends Exception {
        final String code;

        CommandError(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    public Map<String, Object> handle(JsonObject msg) {
        String id = null;
        try {
            if (msg.has("id") && msg.get("id").isJsonPrimitive()) {
                id = msg.get("id").getAsString();
            }
            if (!msg.has("type") || !"command".equals(str(msg.get("type")))) {
                throw new CommandError("BAD_REQUEST", "type must be 'command'");
            }
            if (id == null || id.isEmpty() || id.length() > 32) {
                throw new CommandError("BAD_REQUEST", "id is required (≤ 32 chars)");
            }
            String action = msg.has("action") ? str(msg.get("action")) : null;
            if (action == null) {
                throw new CommandError("BAD_REQUEST", "action is required");
            }
            JsonObject params = msg.has("params") && msg.get("params").isJsonObject() ? msg.getAsJsonObject("params") : new JsonObject();
            Map<String, Object> result = switch (action) {
                case "set_algorithm" -> setAlgorithm(params);
                case "set_weight" -> setWeight(params);
                case "set_rate_limit" -> setRateLimit(params);
                case "close_tunnels" -> closeTunnels(params);
                case "drain" -> setDraining(params, true);
                case "undrain" -> setDraining(params, false);
                case "add_backend", "remove_backend" ->
                        throw new CommandError("NOT_SUPPORTED", "'" + action + "' is an Ext 2 feature that is not built");
                default -> throw new CommandError("UNKNOWN_ACTION", "unknown action '" + action + "'");
            };
            Map<String, Object> ack = new LinkedHashMap<>();
            ack.put("type", "ack");
            ack.put("id", id);
            ack.put("ok", true);
            ack.put("result", result);
            return ack;
        } catch (CommandError e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", e.code);
            err.put("message", e.getMessage());
            Map<String, Object> ack = new LinkedHashMap<>();
            ack.put("type", "ack");
            ack.put("id", id);
            ack.put("ok", false);
            ack.put("error", err);
            return ack;
        }
    }

    private static String str(JsonElement e) {
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private Map<String, Object> setAlgorithm(JsonObject p) throws CommandError {
        String alg = str(p.get("algorithm"));
        if (alg == null) {
            throw new CommandError("BAD_REQUEST", "params.algorithm is required");
        }
        if (!Strategies.NAMES.contains(alg)) {
            throw new CommandError("INVALID_VALUE", "unknown algorithm '" + alg + "'; expected one of " + Strategies.NAMES);
        }
        LoadBalancingStrategy prev = pool.setStrategy(Strategies.create(alg));
        LOG.info("algorithm changed " + prev.name() + " -> " + alg);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("from", prev.name());
        d.put("to", alg);
        events.emit("INFO", "ALGORITHM_CHANGED", null, "Algorithm changed from " + prev.name() + " to " + alg, d);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("algorithm", alg);
        return r;
    }

    private Backend backend(JsonObject p) throws CommandError {
        String id = str(p.get("backendId"));
        if (id == null) {
            throw new CommandError("BAD_REQUEST", "params.backendId is required");
        }
        Optional<Backend> b = pool.find(id);
        if (b.isEmpty()) {
            throw new CommandError("UNKNOWN_BACKEND", "No backend with id '" + id + "'");
        }
        return b.get();
    }

    private Map<String, Object> setWeight(JsonObject p) throws CommandError {
        Backend b = backend(p);
        JsonElement we = p.get("weight");
        int w;
        try {
            if (we == null || !we.isJsonPrimitive() || !we.getAsJsonPrimitive().isNumber()) {
                throw new CommandError("INVALID_VALUE", "weight must be an integer 1..100");
            }
            double dw = we.getAsDouble();
            if (dw != Math.rint(dw)) {
                throw new CommandError("INVALID_VALUE", "weight must be an integer 1..100");
            }
            w = (int) dw;
        } catch (NumberFormatException e) {
            throw new CommandError("INVALID_VALUE", "weight must be an integer 1..100");
        }
        if (w < 1 || w > 100) {
            throw new CommandError("INVALID_VALUE", "weight must be 1..100 (got " + w + ")");
        }
        int from = b.weight();
        b.weight(w);
        pool.topologyChanged();
        LOG.info("weight of " + b.id() + " changed " + from + " -> " + w);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("from", from);
        d.put("to", w);
        events.emit("INFO", "WEIGHT_CHANGED", b.id(), "Weight of " + b.id() + " changed from " + from + " to " + w, d);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("backendId", b.id());
        r.put("weight", w);
        return r;
    }

    private Map<String, Object> setRateLimit(JsonObject p) throws CommandError {
        RateLimiter.Settings s = rateLimiter.settings();
        boolean enabled = s.enabled();
        double capacity = s.capacity();
        double refill = s.refillPerSecond();
        boolean exempt = s.exemptLoopback();
        try {
            if (p.has("enabled")) {
                enabled = bool(p.get("enabled"), "enabled");
            }
            if (p.has("exemptLoopback")) {
                exempt = bool(p.get("exemptLoopback"), "exemptLoopback");
            }
            if (p.has("capacity")) {
                capacity = positive(p.get("capacity"), "capacity");
            }
            if (p.has("refillPerSecond")) {
                refill = positive(p.get("refillPerSecond"), "refillPerSecond");
            }
        } catch (IllegalArgumentException e) {
            throw new CommandError("INVALID_VALUE", e.getMessage());
        }
        RateLimiter.Settings ns = new RateLimiter.Settings(enabled, capacity, refill, exempt);
        rateLimiter.update(ns);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("enabled", enabled);
        d.put("capacity", capacity);
        d.put("refillPerSecond", refill);
        d.put("exemptLoopback", exempt);
        LOG.info("rate limit changed: " + ns);
        events.emit("INFO", "RATE_LIMIT_CHANGED", null, "Rate limit: " + (enabled ? capacity + " burst, " + refill + "/s"
                + (exempt ? ", loopback exempt" : ", loopback limited") : "disabled"), d);
        return new LinkedHashMap<>(d);
    }

    private Map<String, Object> setDraining(JsonObject p, boolean draining) throws CommandError {
        Backend b = backend(p);
        boolean changed;
        synchronized (this) {
            changed = b.draining() != draining;
            b.draining(draining);
        }
        if (changed) {
            pool.topologyChanged();
            LOG.info("backend " + b.id() + (draining ? " draining" : " undrained"));
            events.emit("INFO", draining ? "BACKEND_DRAINING" : "BACKEND_UNDRAINED", b.id(),
                    draining ? "Backend " + b.id() + " is draining: no new requests" : "Backend " + b.id() + " is back in rotation",
                    new LinkedHashMap<>());
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("backendId", b.id());
        r.put("draining", draining);
        return r;
    }

    private Map<String, Object> closeTunnels(JsonObject p) throws CommandError {
        Backend b = backend(p);
        int n = b.closeAllTunnels();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("backendId", b.id());
        r.put("tunnelsClosed", n);
        return r;
    }

    private static boolean bool(JsonElement e, String name) {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(name + " must be true or false");
        }
        return e.getAsBoolean();
    }

    private static double positive(JsonElement e, String name) {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber() || !(e.getAsDouble() > 0) || e.getAsDouble() > 1_000_000) {
            throw new IllegalArgumentException(name + " must be a number > 0");
        }
        return e.getAsDouble();
    }
}
