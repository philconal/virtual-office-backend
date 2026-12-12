package com.virtualoffice.event;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.json.JsonMapper;

@Component
public class EventHub {
    private final Map<UUID, Set<WebSocketSession>> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> lastStatus = new ConcurrentHashMap<>();
    private final JsonMapper json;

    EventHub(JsonMapper json) {
        this.json = json;
    }

    public void register(UUID workspaceId, WebSocketSession s) {
        sessions.computeIfAbsent(workspaceId, k -> ConcurrentHashMap.newKeySet()).add(s);
    }

    public void unregister(UUID workspaceId, WebSocketSession s) {
        var set = sessions.get(workspaceId);
        if (set != null) set.remove(s);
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
        for (var s : set) {
            try {
                synchronized (s) {
                    s.sendMessage(msg);
                }
            } catch (Exception ex) {
                set.remove(s);
            }
        }
    }
}
