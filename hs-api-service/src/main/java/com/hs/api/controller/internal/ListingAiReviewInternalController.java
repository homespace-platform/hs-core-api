package com.hs.api.controller.internal;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.hs.common.dto.ApiResponse;
import com.hs.listing.dto.ai.AiListingReviewDtos;
import com.hs.listing.service.ListingAiReviewService;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;

/** AI moderation worker only (/internal/** needs the gateway secret). */
@RestController
@RequiredArgsConstructor
@RequestMapping("/internal/listings")
@FieldDefaults(level = AccessLevel.PRIVATE, makeFinal = true)
public class ListingAiReviewInternalController {

    ListingAiReviewService aiReviewService;

    @GetMapping("/ai-review-queue")
    public ApiResponse<List<AiListingReviewDtos.QueueItem>> queue(@RequestParam(required = false) Integer limit) {
        return ApiResponse.<List<AiListingReviewDtos.QueueItem>>builder()
                .result(aiReviewService.queue(limit))
                .build();
    }

    @PostMapping("/{listingId}/ai-review")
    public ApiResponse<AiListingReviewDtos.ReviewResult> review(@PathVariable String listingId,
                                                               @RequestBody AiListingReviewDtos.ReviewRequest request) {
        return ApiResponse.<AiListingReviewDtos.ReviewResult>builder()
                .result(aiReviewService.review(listingId, request))
                .build();
    }
}
