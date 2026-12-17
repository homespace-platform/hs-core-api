package com.hs.api.otp;

/** Each feature that needs an email OTP adds one constant here; keys, limits and the email wording follow from it. */
public enum OtpPurpose {
    VIEW_SENSITIVE_INFO("xem thông tin nhạy cảm");

    private final String emailLabel;

    OtpPurpose(String emailLabel) {
        this.emailLabel = emailLabel;
    }

    public String emailLabel() {
        return emailLabel;
    }
}
