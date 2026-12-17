package com.hs.api.controller.user;

import com.hs.api.otp.OtpPurpose;
import com.hs.api.otp.OtpService;
import com.hs.api.otp.SensitiveMask;
import com.hs.common.dto.ApiResponse;
import com.hs.user.dto.response.KycStatusResponse;
import com.hs.user.dto.response.KycVerifiedDetailsResponse;
import com.hs.user.service.KycService;
import com.hs.user.utils.CurrentUserUtils;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/users/me/kyc")
@RequiredArgsConstructor
@FieldDefaults(level = AccessLevel.PRIVATE, makeFinal = true)
public class KycController {

    KycService kycService;
    CurrentUserUtils currentUserUtils;
    OtpService otpService;

    @GetMapping
    public ApiResponse<KycStatusResponse> getMyKyc() {
        String userId = currentUserUtils.getCurrentUserId();
        return ApiResponse.<KycStatusResponse>builder()
                .result(kycService.getCurrentStatus(userId))
                .build();
    }

    @GetMapping("/details")
    public ApiResponse<KycVerifiedDetailsResponse> getMyVerifiedDetails(
            @RequestHeader(value = "X-Otp-Grant", required = false) String otpGrant) {
        String userId = currentUserUtils.getCurrentUserId();
        var details = kycService.getVerifiedDetails(userId);
        boolean unlocked = otpService.hasGrant(userId, OtpPurpose.VIEW_SENSITIVE_INFO, otpGrant);
        return ApiResponse.<KycVerifiedDetailsResponse>builder()
                .result(unlocked ? details : SensitiveMask.mask(details))
                .build();
    }

    @PostMapping("/session/cancel")
    public ApiResponse<KycStatusResponse> cancelSession() {
        String userId = currentUserUtils.getCurrentUserId();
        return ApiResponse.<KycStatusResponse>builder()
                .message("KYC session cancelled")
                .result(kycService.cancelPendingSession(userId))
                .build();
    }
}
