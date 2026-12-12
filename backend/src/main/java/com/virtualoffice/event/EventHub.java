package com.virtualoffice.event;

import com.virtualoffice.agent.Agents;
import com.virtualoffice.workspace.Workspaces;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.json.JsonMapper;

@Component
public class EventHub extends TextWebSocketHandler {
    Map<UUID, Set<ConcurrentWebSocketSessionDecorator>> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> lastStatus = new ConcurrentHashMap<>();
    private final JsonMapper json;
    private final Agents agents;
    private final Workspaces workspaces;

    EventHub(JsonMapper json, Agents agents, Workspaces workspaces) {
        this.json = json;
        this.agents = agents;
        this.workspaces = workspaces;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        UUID workspaceId = (UUID) session.getAttributes().get("workspaceId");
        var d = new ConcurrentWebSocketSessionDecorator(session, 5000, 512 * 1024);
        synchronized (d) {
            add(workspaceId, d);
            var snapshot = new OfficeEvent("snapshot", "SNAPSHOT", null, null, Instant.now().toString(),
                    Map.of("agents", agents.statuses(workspaceId)));
            send(workspaceId, d, new TextMessage(json.writeValueAsString(snapshot)));
        }
        UUID userId = (UUID) session.getAttributes().get("userId");
        if (userId != null && workspaces.select(userId, workspaceId.toString()).isEmpty()) disconnect(workspaceId, userId);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        unregister((UUID) session.getAttributes().get("workspaceId"), session);
    }

    ConcurrentWebSocketSessionDecorator register(UUID workspaceId, WebSocketSession s) {
        var d = new ConcurrentWebSocketSessionDecorator(s, 5000, 512 * 1024);
        add(workspaceId, d);
        return d;
    }

    public void disconnect(UUID workspaceId, UUID userId) {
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
        if (!e.type().equals("AGENT_STATUS_CHANGED")) {
            send(workspaceId, e);
            return;
        }
        long id = Long.parseLong(e.eventId());
        lastStatus.compute(workspaceId + "/" + e.agentId(), (k, last) -> {
            if (last != null && last > id) return last;
            send(workspaceId, e);
            return id;
        });
    }

    private void send(UUID workspaceId, OfficeEvent e) {
        var set = sessions.get(workspaceId);
        if (set == null) return;
        var msg = new TextMessage(json.writeValueAsString(e));
        for (var d : set) {
            synchronized (d) {
                send(workspaceId, d, msg);
            }
        }
    }
}
