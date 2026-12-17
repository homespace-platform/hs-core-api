package com.hs.api.otp;

import com.hs.common.dto.ApiResponse;
import com.hs.user.utils.CurrentUserUtils;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.hs.common.advice.entity.AppException;
import org.springframework.http.HttpStatus;

/** Generic OTP endpoints; the purpose says which feature the code unlocks. */
@RestController
@RequestMapping("/users/me/otp")
@RequiredArgsConstructor
public class OtpController {
    private final OtpService otp;
    private final CurrentUserUtils currentUser;

    public record RequestCode(@NotBlank String purpose) {}

    public record VerifyCode(@NotBlank String purpose, @Pattern(regexp = "\\d{6}", message = "Mã gồm 6 chữ số") String code) {}

    public record RequestResult(String maskedEmail, int expiresInSeconds, int resendAfterSeconds) {}

    @PostMapping("/request")
    public ApiResponse<RequestResult> request(@RequestBody @Valid RequestCode body) {
        var user = currentUser.getCurrentUser();
        var issued = otp.issue(user.getId(), user.getEmail(), purposeOf(body.purpose()));
        return ApiResponse.<RequestResult>builder()
                .result(new RequestResult(maskEmail(user.getEmail()), issued.expiresInSeconds(), issued.resendAfterSeconds()))
                .build();
    }

    @PostMapping("/verify")
    public ApiResponse<OtpService.Granted> verify(@RequestBody @Valid VerifyCode body) {
        return ApiResponse.<OtpService.Granted>builder()
                .result(otp.verify(currentUser.getCurrentUserId(), purposeOf(body.purpose()), body.code()))
                .build();
    }

    static OtpPurpose purposeOf(String value) {
        try {
            return OtpPurpose.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new AppException(1001, "Mục đích xác thực không hợp lệ", HttpStatus.BAD_REQUEST);
        }
    }

    static String maskEmail(String email) {
        int at = email.indexOf('@');
        return at < 2 ? "***" + email.substring(Math.max(at, 0)) : email.charAt(0) + "***" + email.substring(at);
    }
}
