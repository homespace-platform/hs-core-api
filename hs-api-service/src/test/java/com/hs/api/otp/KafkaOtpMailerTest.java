package com.hs.api.otp;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

class KafkaOtpMailerTest {
    @SuppressWarnings("unchecked")
    KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);

    @Test
    void publishesOtpEventKeyedByUserWithoutTheEmailAddress() {
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        new KafkaOtpMailer(kafka, "events").send("u1", "secret@mail.vn", "123456", OtpPurpose.VIEW_SENSITIVE_INFO, 5);

        var payload = ArgumentCaptor.forClass(String.class);
        verify(kafka).send(eq("events"), eq("u1"), payload.capture());
        assertTrue(payload.getValue().contains("\"eventType\":\"OTP_EMAIL_REQUESTED\""));
        assertTrue(payload.getValue().contains("\"recipientId\":\"u1\""));
        assertTrue(payload.getValue().contains("\"code\":\"123456\""));
        assertFalse(payload.getValue().contains("secret@mail.vn"));
    }

    @Test
    void brokerFailureSurfacesSoTheUserIsTold() {
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.failedFuture(new RuntimeException("down")));
        assertThrows(IllegalStateException.class,
                () -> new KafkaOtpMailer(kafka, "events").send("u1", "a@b.vn", "123456", OtpPurpose.VIEW_SENSITIVE_INFO, 5));
    }
}
