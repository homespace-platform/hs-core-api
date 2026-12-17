package com.hs.api.otp;

import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Calls hs-notification-service's internal endpoint, which sends at once and keeps nothing. */
@Component
class HttpOtpMailer implements OtpMailer {
    private final RestClient client;
    private final String secret;

    HttpOtpMailer(@Value("${notification.service.url}") String baseUrl,
            @Value("${homespace.gateway.internal-secret}") String secret) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(12));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.secret = secret;
    }

    @Override
    public void send(String userId, String email, String code, OtpPurpose purpose, int ttlMinutes) {
        client.post().uri("/internal/otp-email")
                .header("X-Internal-Secret", secret)
                .header("X-User-Id", userId)
                .body(Map.of("to", email, "code", code, "purpose", purpose.emailLabel(), "ttlMinutes", ttlMinutes))
                .retrieve().toBodilessEntity();
    }
}
