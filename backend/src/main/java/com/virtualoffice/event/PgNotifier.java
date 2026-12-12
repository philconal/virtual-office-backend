package com.virtualoffice.event;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class PgNotifier {
    private final JdbcClient db;

    PgNotifier(JdbcClient db) {
        this.db = db;
    }

    public void notify(String channel, String json) {
        db.sql("SELECT pg_notify(?, ?)").params(channel, json).query().singleRow();
    }
}
