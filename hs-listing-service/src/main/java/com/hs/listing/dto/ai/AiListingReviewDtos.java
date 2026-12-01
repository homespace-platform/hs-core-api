package com.hs.listing.dto.ai;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Internal AI moderation contract. The queue item carries listing content only: no owner name, phone, email,
 * address text or user ids.
 */
public final class AiListingReviewDtos {
    private AiListingReviewDtos() {}

    public record QueueItem(String listingId, String reviewKey, String kind, String category, String wardId,
                            Boolean ownerVerified, int imageCount, String title, String description,
                            String projectName, String block, String unitCode, String view, BigDecimal area,
                            Integer floor, Integer totalFloors, Integer bedrooms, Integer bathrooms,
                            Integer livingRooms, Integer kitchens, Integer maxOccupants, String furnishing,
                            List<Asset> assets, List<String> customAmenities, BigDecimal price, String priceUnit,
                            Integer depositMonths, Integer minLeaseMonths, Utility electricity, Utility water,
                            List<Fee> customFees, PolicyNotes policyNotes) {}

    public record Asset(String name, String note) {}

    public record Utility(String mode, BigDecimal rate) {}

    public record Fee(String name, BigDecimal amount) {}

    public record PolicyNotes(String pets, String smoking, String sublet, String overnight, String buildingRules,
                              String commonAreas) {}

    public record ReviewRequest(String reviewKey, String verdict, Boolean autoApply, List<String> reasons, String model) {}

    public record ReviewResult(boolean applied, String status) {}

    /** Admin read model of the stored verdict; current = it was given for the listing's current review key. */
    public record AdminAiReview(String verdict, List<String> reasons, Instant reviewedAt, String model, boolean current) {}
}
