package com.virtualoffice.event;

import java.sql.Connection;
import java.util.UUID;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class PgListener implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(PgListener.class);

    private final DataSource dataSource;
    private final EventHub hub;
    private final JsonMapper json;
    private volatile boolean running;
    private Thread thread;

    PgListener(DataSource dataSource, EventHub hub, JsonMapper json) {
        this.dataSource = dataSource;
        this.hub = hub;
        this.json = json;
    }

    @Override
    public synchronized void start() {
        running = true;
        thread = Thread.ofPlatform().name("pg-listener").daemon().start(this::loop);
    }

    @Override
    public synchronized void stop() {
        running = false;
        thread.interrupt();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 2048;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        long backoff = 200;
        boolean failed = false;
        while (running) {
            try (Connection c = dataSource.getConnection(); var st = c.createStatement()) {
                st.execute("LISTEN office_events");
                st.execute("LISTEN office_presence");
                var pg = c.unwrap(PGConnection.class);
                backoff = 200;
                if (failed) hub.resync();
                failed = false;
                while (running) {
                    var received = pg.getNotifications(1000);
                    if (received.length == 0) st.execute("SELECT 1");
                    else for (var n : received) dispatch(n.getName(), n.getParameter());
                }
            } catch (Throwable e) {
                if (!running) return;
                failed = true;
                log.warn("LISTEN connection lost, retrying in {} ms: {}", backoff, e.toString());
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    return;
                }
                backoff = Math.min(backoff * 2, 5000);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void dispatch(String channel, String payload) {
        try {
            if (channel.equals("office_presence")) {
                hub.deliverPresence(payload);
                return;
            }
            var m = json.readValue(payload, java.util.Map.class);
            var workspaceId = UUID.fromString((String) m.get("ws"));
            if ("member_removed".equals(m.get("kind"))) hub.disconnectLocal(workspaceId, UUID.fromString((String) m.get("userId")));
            else hub.deliver(workspaceId, (String) m.get("id"));
        } catch (RuntimeException e) {
            log.warn("bad notification on {}: {}", channel, e.toString());
        }
    }
}
