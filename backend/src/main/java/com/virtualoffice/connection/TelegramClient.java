package com.virtualoffice.connection;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Bot API của Telegram. Base URL cấu hình được ({@code app.telegram.api-base}) để test và dev trỏ vào server giả.
 * Token nằm trong path URL ({@code /bot<token>/...}) và exception I/O của RestClient in cả URL, nên chỗ gọi chỉ được log
 * {@link #describe}, không bao giờ log message của exception (NFR-3).
 */
@Component
public class TelegramClient {
    // Kiểm ở biên trước khi ghép vào URL: token lạ (có "/", "?") sẽ đổi đường dẫn gọi tới.
    private static final Pattern TOKEN = Pattern.compile("\\d+:[A-Za-z0-9_-]{20,}");

    private final RestClient rest;
    private final String base;

    TelegramClient(@Value("${app.telegram.api-base}") String base) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        // getUpdates giữ kết nối tới hết timeout long polling (30 s) nên read timeout phải dài hơn.
        factory.setReadTimeout(Duration.ofSeconds(45));
        this.rest = RestClient.builder().requestFactory(factory).build();
        this.base = base;
    }

    public static boolean validToken(String token) {
        return token != null && TOKEN.matcher(token).matches();
    }

    /** Gọi một method của Bot API, trả về field {@code result}. Telegram báo lỗi bằng mã HTTP nên lỗi thành exception. */
    public Object call(String token, String method, Map<String, Object> body) {
        if (!validToken(token)) throw new IllegalArgumentException("invalid telegram token");
        var res = rest.post().uri(base + "/bot" + token + "/" + method).contentType(MediaType.APPLICATION_JSON)
                .body(body).retrieve().body(Map.class);
        return res == null ? null : res.get("result");
    }

    /** Mô tả lỗi an toàn để log: tên lớp và mã HTTP, không có URL (chứa token). */
    public static String describe(RuntimeException e) {
        return e.getClass().getSimpleName() + (e instanceof RestClientResponseException r ? " status=" + r.getStatusCode().value() : "");
    }
}
