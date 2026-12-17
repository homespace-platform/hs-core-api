package com.hs.api.otp;

import com.hs.user.dto.response.KycVerifiedDetailsResponse;

/** Hides personal KYC fields until the user proves access with an OTP grant. Pass/fail checks stay visible. */
public final class SensitiveMask {
    private static final String HIDDEN = "••••••";

    private SensitiveMask() {}

    public static KycVerifiedDetailsResponse mask(KycVerifiedDetailsResponse d) {
        if (d == null) return null;
        return new KycVerifiedDetailsResponse(
                maskId(d.cccd()), hide(d.fullName()), hide(d.birthDate()), hide(d.permanentAddress()),
                hide(d.gender()), hide(d.issueDate()), hide(d.expirationDate()), hide(d.issuePlace()),
                d.faceMatchPercent(),
                d.documentValid(), d.frontBackIdentical(), d.clearCorners(), d.idQualityGood(),
                d.issueDateQualityGood(), d.unexpired(), d.liveDocument(), d.noWarnings(), d.noOverlayImage(),
                d.eyesOpen(), d.faceNotBlurred(), d.faceValid(), d.faceNotCovered());
    }

    static String hide(String value) {
        return value == null || value.isBlank() ? value : HIDDEN;
    }

    static String maskId(String id) {
        if (id == null || id.isBlank()) return id;
        return id.length() <= 6 ? HIDDEN : id.substring(0, 3) + HIDDEN + id.substring(id.length() - 3);
    }
}
