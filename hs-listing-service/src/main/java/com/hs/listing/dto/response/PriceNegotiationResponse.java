package com.hs.listing.dto.response;

import com.hs.listing.model.constant.PriceNegotiationStatus;
import lombok.Builder;

import java.math.BigDecimal;
import java.time.Instant;

@Builder
public record PriceNegotiationResponse(
        String id,
        String listingId,
        String listingTitle,
        String ownerId,
        String renterId,
        String renterName,
        BigDecimal proposedAmount,
        BigDecimal listingPriceAtRequest,
        BigDecimal currentListingPrice,
        String message,
        PriceNegotiationStatus status,
        String rejectReason,
        Instant respondBy,
        Instant respondedAt,
        Instant createdAt,
        String listingSlug,
        String listingThumbnailUrl,
        String renterAvatarUrl,
        boolean renterVerified
) {}
