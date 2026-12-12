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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
        var hub = new EventHub(new JsonMapper(), null);
        UUID w = UUID.randomUUID();
        hub.register(w, session(w, sent, new ArrayList<>(), false));
        hub.publish(w, status("11", "working"));
        hub.publish(w, status("10", "idle"));
        hub.publish(w, status("12", "idle"));
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).contains("\"eventId\":\"11\"");
        assertThat(sent.get(1)).contains("\"eventId\":\"12\"");
    }

    @Test void failedSendRemovesAndClosesSession() {
        var calls = new ArrayList<String>();
        var hub = new EventHub(new JsonMapper(), null);
        UUID w = UUID.randomUUID();
        hub.register(w, session(w, new ArrayList<>(), calls, true));
        hub.publish(w, status("1", "working"));
        assertThat(calls).containsExactly("close");
        assertThat(hub.sessions).doesNotContainKey(w);
        hub.publish(w, status("2", "idle"));
        assertThat(calls).containsExactly("close");
    }

    @Test void unregisterLastSessionRemovesWorkspaceSet() {
        var hub = new EventHub(new JsonMapper(), null);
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

    @Test void snapshotIsFirstEvenWhenEventPublishedDuringSnapshot() throws Exception {
        UUID w = UUID.randomUUID();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var agents = mock(Agents.class);
        when(agents.statuses(w)).thenAnswer(i -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return Map.of("coding", "idle");
        });
        var hub = new EventHub(new JsonMapper(), agents);
        var sent = new ArrayList<String>();
        var session = session(w, sent, new ArrayList<>(), false);
        var connect = new Thread(() -> hub.afterConnectionEstablished(session));
        connect.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var publisher = new Thread(() -> hub.publish(w, status("5", "working")));
        publisher.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (publisher.getState() != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) Thread.sleep(5);
        release.countDown();
        connect.join(5000);
        publisher.join(5000);
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).contains("\"type\":\"SNAPSHOT\"");
        assertThat(sent.get(1)).contains("\"eventId\":\"5\"");
    }
}
