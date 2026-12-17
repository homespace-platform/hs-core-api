package com.hs.api.otp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes OTP_EMAIL_REQUESTED on the notification events topic and waits for the broker ack, so a failed send
 * is reported to the user. Straight to Kafka, not through the notification outbox table, so the code is never
 * stored in Postgres. The event carries the user id only; notification-service looks the address up itself.
 */
@Component
class KafkaOtpMailer implements OtpMailer {
    private final ObjectMapper json = new ObjectMapper();
    private final KafkaTemplate<String, String> kafka;
    private final String topic;

    KafkaOtpMailer(KafkaTemplate<String, String> kafka, @Value("${notification.events-topic}") String topic) {
        this.kafka = kafka;
        this.topic = topic;
    }

    @Override
    public void send(String userId, String email, String code, OtpPurpose purpose, int ttlMinutes) {
        Instant now = Instant.now();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventId", UUID.randomUUID().toString());
        event.put("eventType", "OTP_EMAIL_REQUESTED");
        event.put("version", 1);
        event.put("occurredAt", now.toString());
        event.put("expiresAt", now.plusSeconds(ttlMinutes * 60L).toString());
        event.put("recipientId", userId);
        event.put("purpose", purpose.emailLabel());
        event.put("ttlMinutes", ttlMinutes);
        event.put("code", code);
        try {
            kafka.send(topic, userId, json.writeValueAsString(event)).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("OTP publish interrupted", interrupted);
        } catch (JsonProcessingException | java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException failure) {
            throw new IllegalStateException("OTP publish failed", failure);
        }
    }
}
