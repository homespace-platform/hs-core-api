package com.hs.api.controller.listing;

import com.hs.api.profile.RequiresCompleteProfile;
import com.hs.common.advice.entity.AppException;
import com.hs.common.advice.entity.enums.ErrorCode;
import com.hs.common.context.UserContext;
import com.hs.common.context.UserContextHolder;
import com.hs.common.dto.ApiResponse;
import com.hs.common.dto.PageResponse;
import com.hs.listing.dto.request.CreatePriceNegotiationRequest;
import com.hs.listing.dto.request.RejectPriceNegotiationRequest;
import com.hs.listing.dto.response.PriceNegotiationResponse;
import com.hs.listing.service.PriceNegotiationService;
import com.hs.user.service.kyc.KycGateService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping({"/price-negotiations", "/api/v1/price-negotiations"})
@RequiredArgsConstructor
@Validated
public class PriceNegotiationController {

    private final PriceNegotiationService service;
    private final KycGateService kycGateService;

    // Renter side. Reuses RENTAL_REQUEST_CREATE (renter) and RENTAL_REQUEST_MANAGE (owner); no new permission.

    @RequiresCompleteProfile
    @PreAuthorize("hasAuthority('RENTAL_REQUEST_CREATE')")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<PriceNegotiationResponse> create(@RequestBody @Valid CreatePriceNegotiationRequest req) {
        String renterId = requireUserId();
        kycGateService.requireVerifiedIdentity(renterId);
        return ApiResponse.<PriceNegotiationResponse>builder()
                .message("Gửi đề xuất giá thành công. Vui lòng chờ chủ nhà phản hồi.")
                .result(service.create(renterId, req))
                .build();
    }

    @GetMapping("/my")
    public PageResponse<PriceNegotiationResponse> getMine(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "10") @Min(1) @Max(50) int size) {
        return service.getMine(requireUserId(), status, page, size);
    }

    @GetMapping("/by-listing/{listingId}/mine")
    public ApiResponse<PriceNegotiationResponse> getMineByListing(@PathVariable String listingId) {
        String userId = optionalUserId();
        return ApiResponse.<PriceNegotiationResponse>builder()
                .result(userId == null ? null : service.getMineByListing(userId, listingId))
                .build();
    }

    // Owner of the listing or the renter only; strangers get 404.
    @GetMapping("/{id}")
    public ApiResponse<PriceNegotiationResponse> getById(@PathVariable String id) {
        return ApiResponse.<PriceNegotiationResponse>builder()
                .result(service.getById(requireUserId(), id))
                .build();
    }

    @PutMapping("/{id}/cancel")
    public ApiResponse<PriceNegotiationResponse> cancel(@PathVariable String id) {
        return ApiResponse.<PriceNegotiationResponse>builder()
                .message("Hủy đề xuất giá thành công.")
                .result(service.cancel(requireUserId(), id))
                .build();
    }

    // Owner side.

    @GetMapping("/owner")
    public PageResponse<PriceNegotiationResponse> getOwner(
            @RequestParam(required = false) String listingId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "10") @Min(1) @Max(50) int size) {
        return service.getOwner(requireUserId(), listingId, status, page, size);
    }

    @RequiresCompleteProfile
    @PreAuthorize("hasAuthority('RENTAL_REQUEST_MANAGE')")
    @PutMapping("/{id}/accept")
    public ApiResponse<PriceNegotiationResponse> accept(@PathVariable String id) {
        return ApiResponse.<PriceNegotiationResponse>builder()
                .message("Chấp thuận đề xuất giá thành công. Giá tin đăng đã được cập nhật; các đề xuất còn chờ của tin này đã bị từ chối.")
                .result(service.accept(requireUserId(), id))
                .build();
    }

    @RequiresCompleteProfile
    @PreAuthorize("hasAuthority('RENTAL_REQUEST_MANAGE')")
    @PutMapping("/{id}/reject")
    public ApiResponse<PriceNegotiationResponse> reject(@PathVariable String id,
            @RequestBody(required = false) @Valid RejectPriceNegotiationRequest req) {
        return ApiResponse.<PriceNegotiationResponse>builder()
                .message("Từ chối đề xuất giá thành công.")
                .result(service.reject(requireUserId(), id, req))
                .build();
    }

    private UserContext userContext() {
        return UserContextHolder.get();
    }

    private String optionalUserId() {
        UserContext c = userContext();
        return c != null && c.userId() != null && !c.userId().isBlank() ? c.userId() : null;
    }

    private String requireUserId() {
        String id = optionalUserId();
        if (id == null) throw new AppException(ErrorCode.UNAUTHENTICATED);
        return id;
    }
}
