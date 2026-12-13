package com.virtualoffice.connection;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface MicrosoftGateway {
    /** fake = provider giả cho demo/dev (FR-11.11): không gọi Microsoft. */
    record App(String tenantId, String clientId, String clientSecret, Boolean fake) {
        public App {
            fake = Boolean.TRUE.equals(fake); // credentials cũ không có field này
        }

        public App(String tenantId, String clientId, String clientSecret) {
            this(tenantId, clientId, clientSecret, false);
        }

        @Override
        public String toString() {
            return "App[tenantId=" + tenantId + ", clientId=" + clientId + ", clientSecret=***, fake=" + fake + "]";
        }
    }

    record Presence(String availability, String activity, boolean outOfOffice) { }

    /** Một khoảng trong lịch: chỉ trạng thái và giờ; tiêu đề/địa điểm bị bỏ ngay lúc đọc (FR-11.5). */
    record BusySlot(String status, Instant start, Instant end) { }

    record DirectoryUser(String objectId, String email, String displayName) { }

    /** Claim của id_token đã kiểm chữ ký, issuer, audience và hạn. */
    record SignedIn(String tenantId, String objectId, String nonce) { }

    /** Lấy token client credentials; sai tenant/client/secret thì ném HttpClientErrorException 400/401. */
    void verify(App app);

    Optional<DirectoryUser> findUser(App app, String email);

    String authorizeUrl(App app, String redirectUri, String state, String nonce, String codeChallenge);

    SignedIn redeem(App app, String code, String redirectUri, String codeVerifier);

    /** Presence theo object id, tối đa 650 id mỗi lần; id không có trong kết quả thì vắng mặt trong map. */
    Map<String, Presence> presences(App app, List<String> objectIds);

    /** Rảnh/bận theo email (chữ thường), tối đa 20 email mỗi lần; email lỗi thì vắng mặt trong map. */
    Map<String, List<BusySlot>> schedules(App app, List<String> emails, Instant from, Instant to);
}
