package com.virtualoffice.event;

import com.virtualoffice.agent.Agents;
import com.virtualoffice.workspace.Workspaces;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.json.JsonMapper;

@Component
public class EventHub extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(EventHub.class);
    Map<UUID, Set<ConcurrentWebSocketSessionDecorator>> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> lastStatus = new ConcurrentHashMap<>();
    private final Map<UUID, Map<UUID, Map<String, Object>>> present = new ConcurrentHashMap<>();
    private final Map<WebSocketSession, long[]> rates = new ConcurrentHashMap<>();
    private static final int PRESENCE_PER_SECOND = 10;
    private final JsonMapper json;
    private final Agents agents;
    private final Workspaces workspaces;
    private final EventQueries queries;
    private final PgNotifier notifier;

    EventHub(JsonMapper json, Agents agents, Workspaces workspaces, EventQueries queries, PgNotifier notifier) {
        this.json = json;
        this.agents = agents;
        this.workspaces = workspaces;
        this.queries = queries;
        this.notifier = notifier;
    }

    private void notify(String channel, String payload) {
        try {
            notifier.notify(channel, payload);
        } catch (RuntimeException e) {
            log.warn("NOTIFY {} failed: {}", channel, e.toString());
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        UUID workspaceId = (UUID) session.getAttributes().get("workspaceId");
        var d = new ConcurrentWebSocketSessionDecorator(session, 5000, 512 * 1024);
        if (session instanceof StandardWebSocketSession s)
            s.getNativeSession().getUserProperties().put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", 5000L);
        synchronized (d) {
            add(workspaceId, d);
            UUID self = (UUID) session.getAttributes().get("userId");
            var others = present.getOrDefault(workspaceId, Map.of()).entrySet().stream()
                    .filter(u -> !Objects.equals(u.getKey(), self)).map(Map.Entry::getValue).toList();
            var snapshot = new OfficeEvent("snapshot", "SNAPSHOT", null, null, Instant.now().toString(),
                    Map.of("agents", agents.statuses(workspaceId), "users", others));
            send(workspaceId, d, new TextMessage(json.writeValueAsString(snapshot)));
        }
        UUID userId = (UUID) session.getAttributes().get("userId");
        if (userId != null && workspaces.select(userId, workspaceId.toString()).isEmpty()) disconnect(workspaceId, userId);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        UUID workspaceId = (UUID) session.getAttributes().get("workspaceId");
        rates.remove(session);
        unregister(workspaceId, session);
        leftIfLast(workspaceId, (UUID) session.getAttributes().get("userId"));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        UUID workspaceId = (UUID) session.getAttributes().get("workspaceId");
        UUID userId = (UUID) session.getAttributes().get("userId");
        if (userId == null || !allow(session)) return;
        try {
            var m = json.readValue(message.getPayload(), Map.class);
            if (!"PRESENCE".equals(m.get("type")) || !(m.get("x") instanceof Number x) || !(m.get("z") instanceof Number z)
                    || !(m.get("rotY") instanceof Number rotY) || !finite(x) || !finite(z) || !finite(rotY)) return;
            var payload = new java.util.HashMap<String, Object>(Map.of("userId", userId.toString(),
                    "displayName", session.getAttributes().get("displayName"), "avatarColor", session.getAttributes().get("avatarColor"),
                    "x", x, "z", z, "rotY", rotY));
            announce(workspaceId, "USER_PRESENCE", payload);
        } catch (RuntimeException ignored) {
        }
    }

    private static boolean finite(Number n) {
        return Double.isFinite(n.doubleValue());
    }

    private boolean allow(WebSocketSession session) {
        long[] ring = rates.computeIfAbsent(session, k -> new long[PRESENCE_PER_SECOND + 1]);
        int i = (int) ring[PRESENCE_PER_SECOND];
        long now = System.currentTimeMillis();
        if (ring[i] != 0 && now - ring[i] < 1000) return false;
        ring[i] = now;
        ring[PRESENCE_PER_SECOND] = (i + 1) % PRESENCE_PER_SECOND;
        return true;
    }

    private void announce(UUID workspaceId, String type, Map<String, Object> payload) {
        notify("office_presence", json.writeValueAsString(Map.of("ws", workspaceId.toString(), "type", type, "payload", payload)));
    }

    /**
     * Sự kiện của agent không ghi vào workspace_events: chỉ phát cho các tab đang mở, qua cùng kênh NOTIFY với
     * presence. Dùng cho dữ liệu không được giữ lịch sử (trạng thái người thật, NFR-5).
     */
    public void announceTransient(UUID workspaceId, String type, String agentSlug, Map<String, Object> payload) {
        var m = new java.util.HashMap<String, Object>();
        m.put("ws", workspaceId.toString());
        m.put("type", type);
        m.put("agent", agentSlug);
        m.put("payload", payload);
        notify("office_presence", json.writeValueAsString(m));
    }

    private void leftIfLast(UUID workspaceId, UUID userId) {
        if (userId == null) return;
        var set = sessions.get(workspaceId);
        if (set != null && set.stream().anyMatch(d -> userId.equals(d.getAttributes().get("userId")))) return;
        announce(workspaceId, "USER_LEFT", Map.of("userId", userId.toString()));
    }

    @SuppressWarnings("unchecked")
    public void deliverPresence(String raw) {
        var m = json.readValue(raw, Map.class);
        UUID workspaceId = UUID.fromString((String) m.get("ws"));
        String type = (String) m.get("type");
        var payload = (Map<String, Object>) m.get("payload");
        if (m.get("agent") != null) {
            send(workspaceId, new OfficeEvent("transient", type, (String) m.get("agent"), null, Instant.now().toString(), payload), null);
            return;
        }
        UUID userId = UUID.fromString((String) payload.get("userId"));
        if (type.equals("USER_LEFT"))
            present.computeIfPresent(workspaceId, (k, users) -> {
                users.remove(userId);
                return users.isEmpty() ? null : users;
            });
        else present.computeIfAbsent(workspaceId, k -> new ConcurrentHashMap<>()).put(userId, payload);
        send(workspaceId, new OfficeEvent("presence", type, null, null, Instant.now().toString(), payload), userId);
    }

    ConcurrentWebSocketSessionDecorator register(UUID workspaceId, WebSocketSession s) {
        var d = new ConcurrentWebSocketSessionDecorator(s, 5000, 512 * 1024);
        add(workspaceId, d);
        return d;
    }

    public void disconnect(UUID workspaceId, UUID userId) {
        disconnectLocal(workspaceId, userId);
        notify("office_events", json.writeValueAsString(Map.of("ws", workspaceId.toString(), "kind", "member_removed", "userId", userId.toString())));
    }

    void disconnectLocal(UUID workspaceId, UUID userId) {
        var set = sessions.get(workspaceId);
        if (set == null) return;
        for (var d : set)
            if (userId.equals(d.getAttributes().get("userId"))) {
                remove(workspaceId, x -> x == d);
                try {
                    d.close(CloseStatus.POLICY_VIOLATION);
                } catch (Exception ignored) {
                }
            }
    }

    void resync() {
        for (var set : sessions.values())
            for (var d : set)
                try {
                    d.close(CloseStatus.SERVICE_RESTARTED);
                } catch (Exception ignored) {
                }
        present.clear();
    }

    private void add(UUID workspaceId, ConcurrentWebSocketSessionDecorator d) {
        sessions.compute(workspaceId, (k, set) -> {
            if (set == null) set = ConcurrentHashMap.newKeySet();
            set.add(d);
            return set;
        });
    }

    public void unregister(UUID workspaceId, WebSocketSession s) {
        remove(workspaceId, d -> d.getDelegate() == s);
    }

    private void remove(UUID workspaceId, java.util.function.Predicate<ConcurrentWebSocketSessionDecorator> match) {
        sessions.computeIfPresent(workspaceId, (k, set) -> {
            set.removeIf(match);
            return set.isEmpty() ? null : set;
        });
    }

    private void send(UUID workspaceId, ConcurrentWebSocketSessionDecorator d, TextMessage msg) {
        try {
            d.sendMessage(msg);
        } catch (Exception ex) {
            remove(workspaceId, x -> x == d);
            try {
                d.close();
            } catch (Exception ignored) {
            }
        }
    }

    public void publish(UUID workspaceId, OfficeEvent e) {
        notify("office_events", json.writeValueAsString(Map.of("ws", workspaceId.toString(), "id", e.eventId())));
    }

    void deliver(UUID workspaceId, String eventId) {
        if (sessions.containsKey(workspaceId)) queries.byId(workspaceId, eventId).ifPresent(e -> deliver(workspaceId, e));
    }

    void deliver(UUID workspaceId, OfficeEvent e) {
        if (!e.type().equals("AGENT_STATUS_CHANGED")) {
            send(workspaceId, e, null);
            return;
        }
        long id = Long.parseLong(e.eventId());
        lastStatus.compute(workspaceId + "/" + e.agentId(), (k, last) -> {
            if (last != null && last > id) return last;
            send(workspaceId, e, null);
            return id;
        });
    }

    private void send(UUID workspaceId, OfficeEvent e, UUID except) {
        var set = sessions.get(workspaceId);
        if (set == null) return;
        var msg = new TextMessage(json.writeValueAsString(e));
        for (var d : set) {
            if (except != null && except.equals(d.getAttributes().get("userId"))) continue;
            synchronized (d) {
                send(workspaceId, d, msg);
            }
        }
    }
}
