package com.hs.api.otp;

/** Delivers the code to the user's inbox. The code must never be logged or stored by the delivery side. */
public interface OtpMailer {
    /** Throws when the email could not be handed to the mail service. */
    void send(String userId, String email, String code, OtpPurpose purpose, int ttlMinutes);
}
