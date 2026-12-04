package com.hs.user.dto.response;

import java.time.Instant;

/** Admin view of KYC: status plus the citizen ID (owner request); no other personal data. */
public record AdminKycStatusResponse(boolean verified, String provider, String providerLabel, Instant verifiedAt, String cccd) {}
