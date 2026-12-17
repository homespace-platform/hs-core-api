package com.hs.api.otp;

import com.hs.common.advice.entity.AppException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Reusable email OTP: {@link #issue} mails a 6-digit code, {@link #verify} swaps a correct code for a short-lived
 * grant, and {@link #requireGrant} is what a protected endpoint calls. Codes are stored only as HMACs.
 */
@Service
public class OtpService {
    static final Duration CODE_TTL = Duration.ofMinutes(5);
    static final Duration GRANT_TTL = Duration.ofMinutes(5);
    static final Duration RESEND_COOLDOWN = Duration.ofSeconds(60);
    static final Duration SEND_WINDOW = Duration.ofHours(1);
    static final int MAX_SENDS_PER_WINDOW = 5;
    static final int MAX_WRONG_TRIES = 5;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final OtpStore store;
    private final OtpMailer mailer;
    private final byte[] hmacKey;

    public OtpService(OtpStore store, OtpMailer mailer,
            @Value("${homespace.gateway.internal-secret}") String secret) {
        this.store = store;
        this.mailer = mailer;
        this.hmacKey = secret.getBytes(StandardCharsets.UTF_8);
    }

    public record Issued(int expiresInSeconds, int resendAfterSeconds) {}

    public record Granted(String grant, int expiresInSeconds) {}

    public Issued issue(String userId, String email, OtpPurpose purpose) {
        if (email == null || email.isBlank()) throw error(2605, "Tài khoản chưa có email để nhận mã.", HttpStatus.BAD_REQUEST);
        if (!store.putIfAbsent(key("cd", purpose, userId), "1", RESEND_COOLDOWN))
            throw error(2602, "Bạn vừa yêu cầu mã. Vui lòng đợi 1 phút rồi thử lại.", HttpStatus.TOO_MANY_REQUESTS);
        if (store.increment(key("cnt", purpose, userId), SEND_WINDOW) > MAX_SENDS_PER_WINDOW)
            throw error(2603, "Bạn đã yêu cầu mã quá nhiều lần. Vui lòng thử lại sau 1 giờ.", HttpStatus.TOO_MANY_REQUESTS);

        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        store.put(key("code", purpose, userId), hmac(userId, purpose, code), CODE_TTL);
        store.delete(key("try", purpose, userId));
        try {
            mailer.send(userId, email, code, purpose, (int) CODE_TTL.toMinutes());
        } catch (RuntimeException failure) {
            store.delete(key("code", purpose, userId), key("cd", purpose, userId));
            throw error(2606, "Chưa gửi được email. Vui lòng thử lại sau ít phút.", HttpStatus.SERVICE_UNAVAILABLE);
        }
        return new Issued((int) CODE_TTL.toSeconds(), (int) RESEND_COOLDOWN.toSeconds());
    }

    public Granted verify(String userId, OtpPurpose purpose, String code) {
        String codeKey = key("code", purpose, userId);
        String expected = store.get(codeKey).orElseThrow(() ->
                error(2601, "Mã đã hết hạn hoặc chưa được gửi. Vui lòng gửi lại mã.", HttpStatus.BAD_REQUEST));
        if (store.increment(key("try", purpose, userId), CODE_TTL) > MAX_WRONG_TRIES) {
            store.delete(codeKey, key("try", purpose, userId));
            throw error(2604, "Bạn nhập sai quá nhiều lần. Vui lòng gửi mã mới.", HttpStatus.TOO_MANY_REQUESTS);
        }
        if (code == null || !constantTimeEquals(expected, hmac(userId, purpose, code)))
            throw error(2601, "Mã không đúng. Vui lòng kiểm tra lại.", HttpStatus.BAD_REQUEST);

        store.delete(codeKey, key("try", purpose, userId));
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String grant = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        store.put(key("grant", purpose, userId), sha256(grant), GRANT_TTL);
        return new Granted(grant, (int) GRANT_TTL.toSeconds());
    }

    /** Throws 403 unless {@code grant} is the live grant this user earned for {@code purpose}. */
    public void requireGrant(String userId, OtpPurpose purpose, String grant) {
        boolean ok = grant != null && !grant.isBlank() && store.get(key("grant", purpose, userId))
                .map(stored -> constantTimeEquals(stored, sha256(grant))).orElse(false);
        if (!ok) throw error(2607, "Cần xác thực mã OTP để xem thông tin này.", HttpStatus.FORBIDDEN);
    }

    public boolean hasGrant(String userId, OtpPurpose purpose, String grant) {
        try {
            requireGrant(userId, purpose, grant);
            return true;
        } catch (AppException denied) {
            return false;
        }
    }

    private static String key(String kind, OtpPurpose purpose, String userId) {
        return "otp:" + kind + ":" + purpose.name() + ":" + userId;
    }

    private String hmac(String userId, OtpPurpose purpose, String code) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((userId + "|" + purpose + "|" + code).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException("HMAC unavailable", failure);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static AppException error(int code, String message, HttpStatus status) {
        return new AppException(code, message, status);
    }
}
