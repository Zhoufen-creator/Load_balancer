package ltm.lb.balancer.admin;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import ltm.lb.balancer.config.LbConfig;
import ltm.lb.balancer.core.Backend;
import ltm.lb.balancer.core.BackendPool;
import ltm.lb.balancer.core.EventSink;
import ltm.lb.balancer.limit.RateLimiter;
import ltm.lb.balancer.strategy.LoadBalancingStrategy;
import ltm.lb.balancer.strategy.ScoringSettings;
import ltm.lb.balancer.strategy.Strategies;
import ltm.lb.common.util.Clock;

/** Validates and applies dashboard commands (API.md §3.4); returns the ack message. */
public final class CommandHandler {
    private static final Logger LOG = Logger.getLogger(CommandHandler.class.getName());
    private static final Pattern BACKEND_ID = Pattern.compile("[A-Za-z0-9_-]{1,16}");

    private final BackendPool pool;
    private final RateLimiter rateLimiter;
    private final EventSink events;
    /** Live DWS settings shared with every DWS instance this handler creates (and the snapshot). */
    private final AtomicReference<ScoringSettings> scoring;
    private final Clock clock;

    /** Own default scoring settings and the system clock (tests that do not need DWS wiring). */
    public CommandHandler(BackendPool pool, RateLimiter rateLimiter, EventSink events) {
        this(pool, rateLimiter, events, new AtomicReference<>(ScoringSettings.defaults()), Clock.SYSTEM);
    }

    public CommandHandler(BackendPool pool, RateLimiter rateLimiter, EventSink events,
            AtomicReference<ScoringSettings> scoring, Clock clock) {
        this.pool = pool;
        this.rateLimiter = rateLimiter;
        this.events = events;
        this.scoring = scoring;
        this.clock = clock;
    }

    /** The live scoring settings reference. */
    public AtomicReference<ScoringSettings> scoring() {
        return scoring;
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
                case "add_backend" -> addBackend(params);
                case "remove_backend" -> removeBackend(params);
                case "set_scoring_weights" -> setScoringWeights(params);
                case "set_scoring_selection" -> setScoringSelection(params);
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
        if (!Strategies.isKnown(alg)) {
            throw new CommandError("INVALID_VALUE", "unknown algorithm '" + alg + "'; expected one of " + Strategies.NAMES);
        }
        alg = Strategies.canonicalName(alg);
        LoadBalancingStrategy prev = pool.setStrategy(Strategies.byName(alg, scoring, clock));
        LOG.info("algorithm changed " + prev.name() + " -> " + alg);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("from", prev.name());
        d.put("to", alg);
        events.emit("INFO", "ALGORITHM_CHANGED", null, "Algorithm changed from " + prev.name() + " to " + alg, d);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("algorithm", alg);
        return r;
    }

    private static final String[] WEIGHT_KEYS = {"cpu", "mem", "load", "latency"};

    /** set_scoring_weights (API.md §3.4): all four keys required, each >= 0, not all 0; normalized to sum 1. */
    private Map<String, Object> setScoringWeights(JsonObject p) throws CommandError {
        double[] w = new double[WEIGHT_KEYS.length];
        for (int i = 0; i < WEIGHT_KEYS.length; i++) {
            JsonElement e = p.get(WEIGHT_KEYS[i]);
            if (e == null || e.isJsonNull()) {
                throw new CommandError("BAD_REQUEST", "params.cpu, mem, load and latency are all required (missing " + WEIGHT_KEYS[i] + ")");
            }
            if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
                throw new CommandError("INVALID_VALUE", WEIGHT_KEYS[i] + " must be a number >= 0");
            }
            try {
                w[i] = e.getAsDouble();
            } catch (NumberFormatException ex) {
                throw new CommandError("INVALID_VALUE", WEIGHT_KEYS[i] + " must be a number >= 0");
            }
        }
        if (!LbConfig.Weights.isValid(w[0], w[1], w[2], w[3])) {
            throw new CommandError("INVALID_VALUE", "weights must each be >= 0 and not all 0");
        }
        ScoringSettings ns;
        try {
            ns = scoring.updateAndGet(s -> s.withWeights(w[0], w[1], w[2], w[3]));
        } catch (IllegalArgumentException ex) {
            throw new CommandError("INVALID_VALUE", ex.getMessage());
        }
        Map<String, Object> weights = weightsOf(ns);
        LOG.info("scoring weights changed: " + weights);
        emitScoringChanged(ns, "Scoring weights set to cpu " + weights.get("cpu") + ", mem " + weights.get("mem")
                + ", load " + weights.get("load") + ", latency " + weights.get("latency"));
        return weights;
    }

    /** set_scoring_selection (API.md §3.4): P2C or BEST. */
    private Map<String, Object> setScoringSelection(JsonObject p) throws CommandError {
        JsonElement e = p.get("selection");
        if (e == null || e.isJsonNull()) {
            throw new CommandError("BAD_REQUEST", "params.selection is required");
        }
        String raw = str(e);
        ScoringSettings.Selection sel;
        try {
            sel = ScoringSettings.Selection.parse(raw);
        } catch (IllegalArgumentException ex) {
            throw new CommandError("INVALID_VALUE", "selection must be P2C or BEST (got " + (raw == null ? e : raw) + ")");
        }
        ScoringSettings ns = scoring.updateAndGet(s -> s.withSelection(sel));
        LOG.info("scoring selection changed: " + sel);
        emitScoringChanged(ns, "Scoring selection set to " + sel);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("selection", sel.name());
        return r;
    }

    private void emitScoringChanged(ScoringSettings s, String message) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("weights", weightsOf(s));
        d.put("selection", s.selection().name());
        events.emit("INFO", "SCORING_CHANGED", null, message, d);
    }

    /** Normalized weights rounded to 3 decimals, as shown in acks, events and snapshots. */
    public static Map<String, Object> weightsOf(ScoringSettings s) {
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("cpu", round3(s.wCpu()));
        w.put("mem", round3(s.wMem()));
        w.put("load", round3(s.wLoad()));
        w.put("latency", round3(s.wLatency()));
        return w;
    }

    static double round3(double v) {
        return Math.round(v * 1000) / 1000.0;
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
        return setDraining(backend(p), draining);
    }

    private Map<String, Object> setDraining(Backend b, boolean draining) {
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

    /** add_backend (FR-31): in-memory only, never written back to the config file (ARCHITECTURE §14). */
    private Map<String, Object> addBackend(JsonObject p) throws CommandError {
        for (String f : new String[] {"id", "host", "port"}) {
            if (!p.has(f) || p.get(f).isJsonNull()) {
                throw new CommandError("BAD_REQUEST", "params." + f + " is required");
            }
        }
        String id = str(p.get("id"));
        if (id == null || !BACKEND_ID.matcher(id).matches()) {
            throw new CommandError("INVALID_VALUE", "id must match [A-Za-z0-9_-]{1,16}");
        }
        String host = str(p.get("host"));
        if (host == null || host.isBlank()) {
            throw new CommandError("INVALID_VALUE", "host must be a non-empty string");
        }
        host = host.trim();
        int port = intIn(p.get("port"), "port", 1, 65535);
        int weight = p.has("weight") && !p.get("weight").isJsonNull() ? intIn(p.get("weight"), "weight", 1, 100) : 1;

        Backend nb = new Backend(id, host, port, weight);
        Optional<Backend> existing = pool.addIfAbsent(nb);
        Backend b = nb;
        if (existing.isPresent()) {
            b = existing.get();
            if (!b.host().equals(host) || b.port() != port) {
                throw new CommandError("CONFLICT", "Backend '" + id + "' already exists at " + b.host() + ":" + b.port());
            }
        } else {
            LOG.info("backend " + id + " registered at " + host + ":" + port + " (weight " + weight + ")");
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("host", host);
            d.put("port", port);
            d.put("weight", weight);
            events.emit("INFO", "BACKEND_REGISTERED", id, "Backend " + id + " registered at " + host + ":" + port, d);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("backendId", b.id());
        r.put("host", b.host());
        r.put("port", b.port());
        r.put("weight", b.weight());
        r.put("status", b.status().name());
        return r;
    }

    /** remove_backend (FR-31): drain now, the LoadBalancer sweep removes it once idle. */
    private Map<String, Object> removeBackend(JsonObject p) throws CommandError {
        Backend b = backend(p);
        setDraining(b, true);
        boolean scheduled = pool.markForRemoval(b);
        if (scheduled) {
            LOG.info("backend " + b.id() + " scheduled for removal when idle");
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("backendId", b.id());
        r.put("draining", true);
        r.put("pendingRemoval", true);
        return r;
    }

    private static int intIn(JsonElement e, String name, int min, int max) throws CommandError {
        String msg = name + " must be an integer " + min + ".." + max;
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
            throw new CommandError("INVALID_VALUE", msg);
        }
        double d;
        try {
            d = e.getAsDouble();
        } catch (NumberFormatException ex) {
            throw new CommandError("INVALID_VALUE", msg);
        }
        if (d != Math.rint(d) || d < min || d > max) {
            throw new CommandError("INVALID_VALUE", msg + " (got " + e.getAsString() + ")");
        }
        return (int) d;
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
