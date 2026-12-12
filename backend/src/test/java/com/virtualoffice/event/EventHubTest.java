package com.virtualoffice.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.json.JsonMapper;

class EventHubTest {
    private static OfficeEvent status(String id, String status) {
        return new OfficeEvent(id, "AGENT_STATUS_CHANGED", "coding", "t", "2026-01-01T00:00:00Z", Map.of("status", status));
    }

    @Test void dropsStaleStatusEvents() {
        var sent = new ArrayList<String>();
        var session = (WebSocketSession) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {WebSocketSession.class}, (p, m, a) -> {
                    if (m.getName().equals("sendMessage")) sent.add(((TextMessage) a[0]).getPayload());
                    return switch (m.getName()) {
                        case "isOpen" -> true;
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> null;
                    };
                });
        var hub = new EventHub(new JsonMapper(), null);
        UUID w = UUID.randomUUID();
        hub.register(w, session);
        hub.publish(w, status("11", "working"));
        hub.publish(w, status("10", "idle"));
        hub.publish(w, status("12", "idle"));
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).contains("\"eventId\":\"11\"");
        assertThat(sent.get(1)).contains("\"eventId\":\"12\"");
    }
}
