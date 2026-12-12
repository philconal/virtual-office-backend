package com.virtualoffice.connection;

import java.util.Optional;

public interface MicrosoftGateway {
    record App(String tenantId, String clientId, String clientSecret) {
        @Override
        public String toString() {
            return "App[tenantId=" + tenantId + ", clientId=" + clientId + ", clientSecret=***]";
        }
    }

    record DirectoryUser(String objectId, String email, String displayName) { }

    /** Claim của id_token đã kiểm chữ ký, issuer, audience và hạn. */
    record SignedIn(String tenantId, String objectId, String nonce) { }

    /** Lấy token client credentials; sai tenant/client/secret thì ném HttpClientErrorException 400/401. */
    void verify(App app);

    Optional<DirectoryUser> findUser(App app, String email);

    String authorizeUrl(App app, String redirectUri, String state, String nonce, String codeChallenge);

    SignedIn redeem(App app, String code, String redirectUri, String codeVerifier);
}
