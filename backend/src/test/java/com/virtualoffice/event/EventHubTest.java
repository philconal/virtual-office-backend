package com.virtualoffice.event;

import static org.assertj.core.api.Assertions.assertThat;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.virtualoffice.agent.Agents;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.json.JsonMapper;

class EventHubTest {
    private static OfficeEvent status(String id, String status) {
        return new OfficeEvent(id, "AGENT_STATUS_CHANGED", "coding", "t", "2026-01-01T00:00:00Z", Map.of("status", status));
    }

    private static WebSocketSession session(UUID workspace, List<String> sent, List<String> calls, boolean failSend) {
        return (WebSocketSession) Proxy.newProxyInstance(EventHubTest.class.getClassLoader(),
                new Class<?>[] {WebSocketSession.class}, (p, m, a) -> {
                    switch (m.getName()) {
                        case "sendMessage" -> {
                            if (failSend) throw new java.io.IOException("boom");
                            synchronized (sent) {
                                sent.add(((TextMessage) a[0]).getPayload());
                            }
                            return null;
                        }
                        case "close" -> {
                            calls.add("close");
                            return null;
                        }
                        case "isOpen" -> {
                            return true;
                        }
                        case "getAttributes" -> {
                            return Map.of("workspaceId", workspace);
                        }
                        case "hashCode" -> {
                            return System.identityHashCode(p);
                        }
                        case "equals" -> {
                            return p == a[0];
                        }
                        default -> {
                            return null;
                        }
                    }
                });
    }

    @Test void dropsStaleStatusEvents() {
        var sent = new ArrayList<String>();
        var hub = new EventHub(new JsonMapper(), null, null, null, null);
        UUID w = UUID.randomUUID();
        hub.register(w, session(w, sent, new ArrayList<>(), false));
        hub.deliver(w, status("11", "working"));
        hub.deliver(w, status("10", "idle"));
        hub.deliver(w, status("12", "idle"));
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).contains("\"eventId\":\"11\"");
        assertThat(sent.get(1)).contains("\"eventId\":\"12\"");
    }

    @Test void failedSendRemovesAndClosesSession() {
        var calls = new ArrayList<String>();
        var hub = new EventHub(new JsonMapper(), null, null, null, null);
        UUID w = UUID.randomUUID();
        hub.register(w, session(w, new ArrayList<>(), calls, true));
        hub.deliver(w, status("1", "working"));
        assertThat(calls).containsExactly("close");
        assertThat(hub.sessions).doesNotContainKey(w);
        hub.deliver(w, status("2", "idle"));
        assertThat(calls).containsExactly("close");
    }

    @Test void unregisterLastSessionRemovesWorkspaceSet() {
        var hub = new EventHub(new JsonMapper(), null, null, null, null);
        UUID w = UUID.randomUUID();
        var s1 = session(w, new ArrayList<>(), new ArrayList<>(), false);
        var s2 = session(w, new ArrayList<>(), new ArrayList<>(), false);
        hub.register(w, s1);
        hub.register(w, s2);
        hub.unregister(w, s1);
        assertThat(hub.sessions).containsKey(w);
        hub.unregister(w, s2);
        assertThat(hub.sessions).doesNotContainKey(w);
    }

    @Test void snapshotIsFirstEvenWhenEventPublishedRightAfterSessionInserted() {
        UUID w = UUID.randomUUID();
        var agents = mock(Agents.class);
        when(agents.statuses(w)).thenReturn(Map.of("coding", "idle"));
        var hub = new EventHub(new JsonMapper(), agents, null, null, null);
        hub.sessions = new ConcurrentHashMap<>() {
            @Override public Set<ConcurrentWebSocketSessionDecorator> compute(UUID key,
                    BiFunction<? super UUID, ? super Set<ConcurrentWebSocketSessionDecorator>, ? extends Set<ConcurrentWebSocketSessionDecorator>> f) {
                var result = super.compute(key, f);
                var publisher = new Thread(() -> hub.deliver(w, status("5", "working")));
                publisher.start();
                try {
                    publisher.join(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return result;
            }
        };
        var sent = new ArrayList<String>();
        hub.afterConnectionEstablished(session(w, sent, new ArrayList<>(), false));
        long deadline = System.currentTimeMillis() + 5000;
        while (sent.size() < 2 && System.currentTimeMillis() < deadline) Thread.onSpinWait();
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).contains("\"type\":\"SNAPSHOT\"");
        assertThat(sent.get(1)).contains("\"eventId\":\"5\"");
    }
}
