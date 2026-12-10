package ltm.lb.balancer.admin;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import ltm.lb.common.server.MiniHttpServer;
import ltm.lb.common.util.Json;
import ltm.lb.common.ws.WebSocketSession;

/**
 * Backend self-registration over {@code /ws/register} (FR-31, API.md §3.5). Validation and effects are delegated to the
 * {@code add_backend} / {@code remove_backend} commands of {@link CommandHandler}. Closing the socket changes nothing: health
 * checks decide (D-007).
 */
public final class RegistrationHandler implements MiniHttpServer.WsHandler {
    private static final Logger LOG = Logger.getLogger(RegistrationHandler.class.getName());
    private static final String ATTR_ID = "registeredId";

    private final CommandHandler commands;

    public RegistrationHandler(CommandHandler commands) {
        this.commands = commands;
    }

    /**
     * Processes one text frame. {@code state} is the per-socket state (the id registered on this socket, if any).
     *
     * @return the JSON reply to send, or {@code null} when there is nothing to answer
     */
    public String handleText(Map<String, Object> state, String text) {
        try {
            return process(state, text);
        } catch (RuntimeException e) {
            return error("BAD_REQUEST", "invalid message");
        }
    }

    private String process(Map<String, Object> state, String text) {
        JsonObject msg = Json.parseObject(text);
        JsonElement t = msg.get("type");
        String type = t != null && t.isJsonPrimitive() ? t.getAsString() : null;
        if (type == null) {
            return error("BAD_REQUEST", "type is required");
        }
        switch (type) {
            case "register": {
                JsonObject params = new JsonObject();
                for (String f : new String[] {"id", "host", "port", "weight"}) {
                    if (msg.has(f)) {
                        params.add(f, msg.get(f));
                    }
                }
                Optional<String> err = run("add_backend", params);
                if (err.isPresent()) {
                    return err.get();
                }
                String id = params.get("id").getAsString();
                state.put(ATTR_ID, id);
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("type", "registered");
                reply.put("id", id);
                return Json.toJson(reply);
            }
            case "metrics":
                LOG.log(Level.FINE, "backend metrics: {0}", text);
                return null;
            case "deregister": {
                Object id = state.get(ATTR_ID);
                if (id == null) {
                    return error("BAD_REQUEST", "deregister before register on this socket");
                }
                JsonObject params = new JsonObject();
                params.addProperty("backendId", (String) id);
                Optional<String> err = run("remove_backend", params);
                if (err.isPresent()) {
                    return err.get();
                }
                state.remove(ATTR_ID);
                return null;
            }
            default:
                return error("BAD_REQUEST", "unknown message type '" + type + "'");
        }
    }

    /** Runs a command; returns the error reply on failure, empty on success. */
    @SuppressWarnings("unchecked")
    private Optional<String> run(String action, JsonObject params) {
        JsonObject cmd = new JsonObject();
        cmd.addProperty("type", "command");
        cmd.addProperty("id", "reg");
        cmd.addProperty("action", action);
        cmd.add("params", params);
        Map<String, Object> ack = commands.handle(cmd);
        if (Boolean.TRUE.equals(ack.get("ok"))) {
            return Optional.empty();
        }
        Map<String, Object> e = (Map<String, Object>) ack.get("error");
        return Optional.of(error(String.valueOf(e.get("code")), String.valueOf(e.get("message"))));
    }

    private static String error(String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "error");
        m.put("code", code);
        m.put("message", message);
        return Json.toJson(m);
    }

    @Override
    public void onMessage(WebSocketSession session, WebSocketSession.Message msg) throws IOException {
        String reply = handleText(session.attributes(), msg.text());
        if (reply != null) {
            session.sendText(reply);
        }
    }

    @Override
    public void onClose(WebSocketSession session) {
        Object id = session.attributes().get(ATTR_ID);
        if (id != null) {
            LOG.info("registration socket closed; backend " + id + " stays in the pool (health checks decide)");
        }
    }
}
