package com.hs.api.controller.listing;

import com.hs.api.profile.RequiresCompleteProfile;
import com.hs.common.context.*;
import com.hs.common.dto.ApiResponse;
import com.hs.common.dto.PageResponse;
import com.hs.listing.dto.request.ChangeListingStatusRequest;
import com.hs.listing.dto.request.CreateListingRequest;
import com.hs.listing.dto.response.CreateListingResponse;
import com.hs.listing.dto.response.ListingDetailResponse;
import com.hs.listing.dto.response.MyListingSummaryResponse;
import com.hs.listing.service.ListingQueryService;
import com.hs.listing.service.ListingReportService;
import com.hs.listing.service.ListingService;
import com.hs.listing.service.ListingStatusService;
import com.hs.listing.model.constant.ListingStatus;
import com.hs.user.service.kyc.KycGateService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;

@RestController
@RequestMapping("/listings")
@RequiredArgsConstructor
@Validated
public class ListingController {
    private final ListingService listingService;
    private final ListingQueryService listingQueryService;
    private final ListingStatusService listingStatusService;
    private final KycGateService kycGateService;
    private final ListingReportService reports;

    public record ReportRequest(@jakarta.validation.constraints.NotBlank
                                @jakarta.validation.constraints.Size(max = 1000) String reason) {}

    @PostMapping("/{listingId}/reports")
    @RequiresCompleteProfile
    @PreAuthorize("hasAuthority('COMPLAINT_CREATE')")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Void> report(@PathVariable String listingId, @Valid @RequestBody ReportRequest request) {
        reports.submit(listingId, currentUserId(), request.reason());
        return ApiResponse.<Void>builder().message("Đã gửi báo cáo cho quản trị viên.").build();
    }

    @RequiresCompleteProfile
    @PreAuthorize("hasAuthority('LISTING_POST')")
    @PostMapping({"", "/upsert"})
    public ResponseEntity<ApiResponse<CreateListingResponse>> upsert(
            @RequestBody @Valid CreateListingRequest request) {
        String userId = currentUserId();
        kycGateService.requireVerifiedIdentity(userId);
        boolean updating = request.id() != null && !request.id().isBlank();
        var body = ApiResponse.<CreateListingResponse>builder()
                .message(request.submissionAction() == com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT
                        ? "Listing saved as draft" : "Listing submitted for review")
                .result(listingService.upsert(userId, request))
                .build();
        return ResponseEntity.status(updating ? HttpStatus.OK : HttpStatus.CREATED).body(body);
    }

    @GetMapping("/me")
    public PageResponse<MyListingSummaryResponse> getMyListings(
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "10") @Min(1) int size,
            @RequestParam(required = false) ListingStatus status,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String keyword) {
        return listingQueryService.getMyListings(currentUserId(), page, size, status, branchId, keyword);
    }

    @GetMapping("/me/counts")
    public ApiResponse<java.util.Map<String, Long>> getMyListingCounts() {
        return ApiResponse.<java.util.Map<String, Long>>builder()
                .result(listingQueryService.getMyListingStatusCounts(currentUserId()))
                .build();
    }

    @GetMapping("/{listingId}")
    public ApiResponse<ListingDetailResponse> getById(@PathVariable String listingId) {
        return ApiResponse.<ListingDetailResponse>builder()
                .result(listingQueryService.getById(currentUserId(), listingId))
                .build();
    }

    @GetMapping("/by-slug/{slug}")
    public ApiResponse<ListingDetailResponse> getBySlug(@PathVariable String slug) {
        return ApiResponse.<ListingDetailResponse>builder()
                .result(listingQueryService.getBySlug(currentUserId(), slug))
                .build();
    }

    @RequiresCompleteProfile
    @PreAuthorize("hasAuthority('LISTING_POST')")
    @PatchMapping("/{listingId}/status")
    public ApiResponse<ListingDetailResponse> changeStatus(
            @PathVariable String listingId,
            @RequestBody @Valid ChangeListingStatusRequest request) {
        return ApiResponse.<ListingDetailResponse>builder()
                .message("Listing status updated")
                .result(applyOwnerStatus(listingId, request.status(), request.reason()))
                .build();
    }

    @RequiresCompleteProfile
    @PreAuthorize("hasAuthority('LISTING_POST')")
    @PatchMapping("/{listingId}/hide")
    public ApiResponse<ListingDetailResponse> hide(@PathVariable String listingId) {
        return ApiResponse.<ListingDetailResponse>builder()
                .message("Listing hidden")
                .result(applyOwnerStatus(listingId, ListingStatus.HIDDEN, null))
                .build();
    }

    private ListingDetailResponse applyOwnerStatus(String listingId, ListingStatus status, String reason) {
        String ownerId = currentUserId();
        listingStatusService.changeByOwner(ownerId, listingId, status, reason);
        return listingQueryService.getById(ownerId, listingId);
    }

    private String currentUserId() {
        UserContext context = UserContextHolder.get();
        return context == null ? null : context.userId();
    }
}
