package com.virtualoffice.connection;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

@Component
class HttpMicrosoftGateway implements MicrosoftGateway {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final RestClient rest;
    private final String login;
    private final String graph;

    HttpMicrosoftGateway(@Value("${app.microsoft-login-url:https://login.microsoftonline.com}") String login,
            @Value("${app.microsoft-graph-url:https://graph.microsoft.com/v1.0}") String graph) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
        factory.setReadTimeout(TIMEOUT);
        this.rest = RestClient.builder().requestFactory(factory).build();
        this.login = login;
        this.graph = graph;
    }

    @Override
    public void verify(App app) {
        appToken(app);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<DirectoryUser> findUser(App app, String email) {
        String token = appToken(app);
        String select = "?$select=id,mail,userPrincipalName,displayName";
        try {
            var u = rest.get().uri(URI.create(graph + "/users/" + enc(email) + select)).headers(h -> h.setBearerAuth(token))
                    .retrieve().body(Map.class);
            return Optional.ofNullable(u).map(HttpMicrosoftGateway::user);
        } catch (HttpClientErrorException.NotFound e) {
            // Email khác UPN (alias): tra theo mail. Dấu ' trong OData nhân đôi để không thoát khỏi chuỗi.
            String filter = "mail eq '" + email.replace("'", "''") + "'";
            var page = rest.get().uri(URI.create(graph + "/users" + select + "&$filter=" + enc(filter).replace("+", "%20")))
                    .headers(h -> h.setBearerAuth(token)).retrieve().body(Map.class);
            var list = page == null ? List.<Map<String, Object>>of() : (List<Map<String, Object>>) page.get("value");
            return list == null || list.size() != 1 ? Optional.empty() : Optional.of(user(list.getFirst()));
        }
    }

    @Override
    public String authorizeUrl(App app, String redirectUri, String state, String nonce, String codeChallenge) {
        return login + "/" + enc(app.tenantId()) + "/oauth2/v2.0/authorize?client_id=" + enc(app.clientId())
                + "&response_type=code&response_mode=query&scope=" + enc("openid profile")
                + "&redirect_uri=" + enc(redirectUri) + "&state=" + enc(state) + "&nonce=" + enc(nonce)
                + "&code_challenge=" + enc(codeChallenge) + "&code_challenge_method=S256&prompt=select_account";
    }

    @Override
    @SuppressWarnings("unchecked")
    public SignedIn redeem(App app, String code, String redirectUri, String codeVerifier) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "authorization_code");
        form.add("client_id", app.clientId());
        form.add("client_secret", app.clientSecret());
        form.add("code", code);
        form.add("redirect_uri", redirectUri);
        form.add("code_verifier", codeVerifier);
        form.add("scope", "openid profile");
        var res = rest.post().uri(URI.create(tokenUrl(app))).contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form)
                .retrieve().body(Map.class);
        String idToken = res == null ? null : (String) res.get("id_token");
        if (idToken == null) throw new IllegalStateException("Microsoft không trả id_token");
        var decoder = NimbusJwtDecoder.withJwkSetUri(login + "/" + enc(app.tenantId()) + "/discovery/v2.0/keys").build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(login + "/" + app.tenantId() + "/v2.0"),
                jwt -> jwt.getAudience() != null && jwt.getAudience().contains(app.clientId())
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "aud", null))));
        var jwt = decoder.decode(idToken);
        return new SignedIn(jwt.getClaimAsString("tid"), jwt.getClaimAsString("oid"), jwt.getClaimAsString("nonce"));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Presence> presences(App app, List<String> objectIds) {
        var out = new HashMap<String, Presence>();
        if (objectIds.isEmpty()) return out;
        String token = appToken(app);
        var res = rest.post().uri(URI.create(graph + "/communications/getPresencesByUserId"))
                .headers(h -> h.setBearerAuth(token)).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("ids", objectIds)).retrieve().body(Map.class);
        var list = res == null ? null : (List<Map<String, Object>>) res.get("value");
        if (list == null) return out;
        for (var p : list) {
            var ooo = (Map<String, Object>) p.get("outOfOfficeSettings");
            out.put(String.valueOf(p.get("id")).toLowerCase(), new Presence((String) p.get("availability"),
                    (String) p.get("activity"), ooo != null && Boolean.TRUE.equals(ooo.get("isOutOfOffice"))));
        }
        return out;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, List<BusySlot>> schedules(App app, List<String> emails, Instant from, Instant to) {
        var out = new HashMap<String, List<BusySlot>>();
        if (emails.isEmpty()) return out;
        String token = appToken(app);
        // getSchedule gọi qua một mailbox bất kỳ trong tenant; giờ trả về theo UTC khi không gửi Prefer.
        var body = Map.of("schedules", emails,
                "startTime", Map.of("dateTime", UTC.format(from), "timeZone", "UTC"),
                "endTime", Map.of("dateTime", UTC.format(to), "timeZone", "UTC"),
                "availabilityViewInterval", 15);
        var res = rest.post().uri(URI.create(graph + "/users/" + enc(emails.getFirst()) + "/calendar/getSchedule"))
                .headers(h -> h.setBearerAuth(token)).contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(Map.class);
        var list = res == null ? null : (List<Map<String, Object>>) res.get("value");
        if (list == null) return out;
        for (var sched : list) {
            if (sched.get("error") != null || sched.get("scheduleId") == null) continue;
            var items = (List<Map<String, Object>>) sched.get("scheduleItems");
            var slots = new ArrayList<BusySlot>();
            if (items != null)
                for (var it : items) // chỉ đọc status/start/end; subject, location, isPrivate bị bỏ qua
                    slots.add(new BusySlot((String) it.get("status"), time(it.get("start")), time(it.get("end"))));
            out.put(sched.get("scheduleId").toString().toLowerCase(), slots);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Instant time(Object dtz) {
        String dt = (String) ((Map<String, Object>) dtz).get("dateTime");
        // Graph trả "2026-12-13T09:00:00.0000000" (UTC, không có offset, 7 chữ số thập phân).
        return LocalDateTime.parse(dt.length() > 26 ? dt.substring(0, 26) : dt).toInstant(ZoneOffset.UTC);
    }

    @SuppressWarnings("unchecked")
    private String appToken(App app) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "client_credentials");
        form.add("client_id", app.clientId());
        form.add("client_secret", app.clientSecret());
        form.add("scope", "https://graph.microsoft.com/.default");
        var res = rest.post().uri(URI.create(tokenUrl(app))).contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form)
                .retrieve().body(Map.class);
        String token = res == null ? null : (String) res.get("access_token");
        if (token == null) throw new IllegalStateException("Microsoft không trả access_token");
        return token;
    }

    private String tokenUrl(App app) {
        return login + "/" + enc(app.tenantId()) + "/oauth2/v2.0/token";
    }

    private static DirectoryUser user(Map<String, Object> u) {
        Object mail = u.get("mail") != null ? u.get("mail") : u.get("userPrincipalName");
        return new DirectoryUser((String) u.get("id"), mail == null ? null : mail.toString().toLowerCase(),
                (String) u.get("displayName"));
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
