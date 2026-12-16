package com.virtualoffice.auth;

import com.virtualoffice.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class LoginRateLimiter {
    private static final int MAX = 10;
    private static final Duration WINDOW = Duration.ofMinutes(15);

    private final Map<String, Deque<Instant>> hits = new HashMap<>();
    private final java.util.List<IpAddressMatcher> trusted;

    public LoginRateLimiter(AppProperties props) {
        this.trusted = props.trustedProxies().stream().map(IpAddressMatcher::new).toList();
    }

    public String clientIp(HttpServletRequest req) {
        String remote = req.getRemoteAddr();
        String xff = req.getHeader("X-Forwarded-For");
        if (xff == null || !isTrusted(remote)) return remote;
        String[] hops = xff.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = hops[i].strip();
            if (!hop.isEmpty() && !isTrusted(hop)) return hop;
        }
        return remote;
    }

    public synchronized void check(String ip, String email) {
        Instant now = Instant.now();
        hits.values().removeIf(q -> prune(q, now).isEmpty());
        var byIp = hits.computeIfAbsent("ip:" + ip, k -> new ArrayDeque<>());
        var byEmail = hits.computeIfAbsent("email:" + email, k -> new ArrayDeque<>());
        if (byIp.size() >= MAX || byEmail.size() >= MAX)
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Thử đăng nhập quá nhiều lần, chờ 15 phút");
        byIp.add(now);
        byEmail.add(now);
    }

    /** Lần thử vừa ghi bằng {@link #check} thành công: không tính vào hạn mức (chỉ đăng nhập sai mới bị đếm). */
    public synchronized void succeeded(String ip, String email) {
        var byIp = hits.get("ip:" + ip);
        var byEmail = hits.get("email:" + email);
        if (byIp != null) byIp.pollLast();
        if (byEmail != null) byEmail.pollLast();
    }

    public synchronized void reset() {
        hits.clear();
    }

    private static Deque<Instant> prune(Deque<Instant> q, Instant now) {
        while (!q.isEmpty() && q.peekFirst().isBefore(now.minus(WINDOW))) q.pollFirst();
        return q;
    }

    private boolean isTrusted(String ip) {
        try {
            return trusted.stream().anyMatch(m -> m.matches(ip));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
