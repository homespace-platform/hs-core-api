package com.hs.api.otp;

import static org.junit.jupiter.api.Assertions.*;

import com.hs.common.advice.entity.AppException;
import com.hs.user.dto.response.KycVerifiedDetailsResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OtpServiceTest {
    static final OtpPurpose P = OtpPurpose.VIEW_SENSITIVE_INFO;

    static class MemoryStore implements OtpStore {
        final Map<String, String> data = new HashMap<>();
        public void put(String k, String v, Duration t) { data.put(k, v); }
        public Optional<String> get(String k) { return Optional.ofNullable(data.get(k)); }
        public boolean putIfAbsent(String k, String v, Duration t) { return data.putIfAbsent(k, v) == null; }
        public long increment(String k, Duration t) { return Long.parseLong(data.merge(k, "1", (a, b) -> String.valueOf(Long.parseLong(a) + 1))); }
        public void delete(String... ks) { for (String k : ks) data.remove(k); }
    }

    MemoryStore store;
    List<String> sentCodes;
    boolean mailFails;
    OtpService otp;

    @BeforeEach
    void setUp() {
        store = new MemoryStore();
        sentCodes = new ArrayList<>();
        mailFails = false;
        otp = new OtpService(store, (userId, email, code, purpose, ttl) -> {
            if (mailFails) throw new IllegalStateException("mail down");
            sentCodes.add(code);
        }, "test-secret-test-secret-test-secret");
    }

    int status(AppException e) { return e.getCode(); }

    @Test
    void correctCodeGivesGrantThatUnlocksOnlyThatUser() {
        otp.issue("u1", "a@b.vn", P);
        String grant = otp.verify("u1", P, sentCodes.getFirst()).grant();
        assertTrue(otp.hasGrant("u1", P, grant));
        assertFalse(otp.hasGrant("u2", P, grant));
        assertFalse(otp.hasGrant("u1", P, grant + "x"));
        assertFalse(otp.hasGrant("u1", P, null));
    }

    @Test
    void codeIsSixDigitsAndSingleUse() {
        otp.issue("u1", "a@b.vn", P);
        String code = sentCodes.getFirst();
        assertTrue(code.matches("\\d{6}"));
        otp.verify("u1", P, code);
        assertEquals(2601, status(assertThrows(AppException.class, () -> otp.verify("u1", P, code))));
    }

    @Test
    void wrongCodeIsRejectedAndLocksAfterFiveTries() {
        otp.issue("u1", "a@b.vn", P);
        String real = sentCodes.getFirst();
        String wrong = real.equals("000000") ? "111111" : "000000";
        for (int i = 0; i < 5; i++)
            assertEquals(2601, status(assertThrows(AppException.class, () -> otp.verify("u1", P, wrong))));
        assertEquals(2604, status(assertThrows(AppException.class, () -> otp.verify("u1", P, real))));
        assertEquals(2601, status(assertThrows(AppException.class, () -> otp.verify("u1", P, real))));
    }

    @Test
    void resendIsThrottledAndMailFailureReleasesTheCooldown() {
        otp.issue("u1", "a@b.vn", P);
        assertEquals(2602, status(assertThrows(AppException.class, () -> otp.issue("u1", "a@b.vn", P))));

        mailFails = true;
        assertEquals(2606, status(assertThrows(AppException.class, () -> otp.issue("u2", "a@b.vn", P))));
        mailFails = false;
        assertDoesNotThrow(() -> otp.issue("u2", "a@b.vn", P));
    }

    @Test
    void missingEmailIsRejected() {
        assertEquals(2605, status(assertThrows(AppException.class, () -> otp.issue("u1", " ", P))));
    }

    @Test
    void protectedEndpointsDenyWithoutGrant() {
        assertEquals(2607, status(assertThrows(AppException.class, () -> otp.requireGrant("u1", P, null))));
    }

    @Test
    void kycMaskHidesPersonalFieldsOnly() {
        var d = new KycVerifiedDetailsResponse("075204022672", "NGUYEN VAN MINH", "29/11/2026", "AN VIEN", "Nam",
                "06/12/2026", "03/01/2027", "DONG NAI", 100.0, true, true, true, true, true, true, true, true, true, true, true, true, true);
        var m = SensitiveMask.mask(d);
        assertEquals("075••••••672", m.cccd());
        assertEquals("••••••", m.fullName());
        assertEquals("••••••", m.permanentAddress());
        assertEquals(100.0, m.faceMatchPercent());
        assertTrue(m.documentValid());
        assertNull(SensitiveMask.mask(null));
    }
}
