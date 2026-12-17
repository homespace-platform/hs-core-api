package com.hs.api.otp;

import java.time.Duration;
import java.util.Optional;

/** Small key/value port so the OTP rules can be tested without Redis. */
public interface OtpStore {
    void put(String key, String value, Duration ttl);

    Optional<String> get(String key);

    /** True when the key was absent and is now set. */
    boolean putIfAbsent(String key, String value, Duration ttl);

    /** Adds one; the TTL starts with the first increment. */
    long increment(String key, Duration ttl);

    void delete(String... keys);
}
