package com.virtualoffice.usage;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class Usage {
    public record UsagePayload(String model, long inputTokens, long outputTokens, long cacheReadTokens) { }

    public record UsageReport(BigDecimal totalUsd, BigDecimal budgetUsd, Map<String, BigDecimal> byAgent, Map<String, BigDecimal> byModel) { }

    private static final String THIS_MONTH = "created_at >= date_trunc('month', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC'";

    private final JdbcClient db;
    private final Pricing pricing;

    Usage(JdbcClient db, Pricing pricing) {
        this.db = db;
        this.pricing = pricing;
    }

    public Optional<Map<String, Object>> record(UUID executionId, UUID ws, UsagePayload u) {
        long in = Math.max(0, u.inputTokens()), out = Math.max(0, u.outputTokens()), cache = Math.max(0, u.cacheReadTokens());
        String model = u.model() == null || u.model().isBlank() ? "unknown" : u.model();
        db.sql("""
                INSERT INTO usage_records (execution_id, workspace_id, model, input_tokens, output_tokens, cache_read_tokens, cost_usd)
                VALUES (?, ?, ?, ?, ?, ?, ?)""")
                .params(executionId, ws, model, in, out, cache, pricing.cost(model, in, out, cache)).update();
        BigDecimal spent = spentThisMonth(ws), budget = budget(ws);
        if (spent.compareTo(budget) < 0) return Optional.empty();
        db.sql("SELECT pg_advisory_xact_lock(hashtext('budget:' || ?))").param(ws.toString()).query().listOfRows();
        boolean sentToday = db.sql("""
                SELECT EXISTS (SELECT 1 FROM workspace_events WHERE workspace_id = ? AND type = 'BUDGET_EXCEEDED'
                  AND created_at >= date_trunc('day', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC')""")
                .param(ws).query(Boolean.class).single();
        return sentToday ? Optional.empty() : Optional.of(Map.of("spentUsd", spent, "budgetUsd", budget));
    }

    public BigDecimal spentThisMonth(UUID ws) {
        return db.sql("SELECT coalesce(sum(cost_usd), 0)::numeric(10,4) FROM usage_records WHERE workspace_id = ? AND " + THIS_MONTH)
                .param(ws).query(BigDecimal.class).single();
    }

    public UsageReport report(UUID ws, YearMonth month) {
        var from = month.atDay(1).atStartOfDay().atOffset(ZoneOffset.UTC);
        var to = month.plusMonths(1).atDay(1).atStartOfDay().atOffset(ZoneOffset.UTC);
        var byAgent = new LinkedHashMap<String, BigDecimal>();
        var byModel = new LinkedHashMap<String, BigDecimal>();
        db.sql("""
                SELECT a.slug AS k, sum(u.cost_usd)::numeric(10,4) AS c
                FROM usage_records u JOIN agent_executions e ON e.id = u.execution_id JOIN agents a ON a.id = e.agent_id
                WHERE u.workspace_id = :w AND u.created_at >= :from AND u.created_at < :to GROUP BY a.slug ORDER BY c DESC, k""")
                .param("w", ws).param("from", from).param("to", to)
                .query((rs, i) -> byAgent.put(rs.getString("k"), rs.getBigDecimal("c"))).list();
        db.sql("""
                SELECT u.model AS k, sum(u.cost_usd)::numeric(10,4) AS c
                FROM usage_records u
                WHERE u.workspace_id = :w AND u.created_at >= :from AND u.created_at < :to GROUP BY u.model ORDER BY c DESC, k""")
                .param("w", ws).param("from", from).param("to", to)
                .query((rs, i) -> byModel.put(rs.getString("k"), rs.getBigDecimal("c"))).list();
        BigDecimal total = byModel.values().stream().reduce(BigDecimal.ZERO.setScale(4), BigDecimal::add);
        return new UsageReport(total, budget(ws), byAgent, byModel);
    }

    private BigDecimal budget(UUID ws) {
        return db.sql("SELECT monthly_budget_usd FROM workspaces WHERE id = ?").param(ws).query(BigDecimal.class).single();
    }
}
