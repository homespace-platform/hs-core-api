package com.hs.listing.model;

import com.hs.common.persistence.BaseEntity;
import com.hs.listing.model.constant.PriceNegotiationStatus;
import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "price_negotiations", indexes = {
        @Index(name = "idx_price_negotiation_listing_status", columnList = "listing_id, status"),
        @Index(name = "idx_price_negotiation_owner_created", columnList = "owner_id, created_at"),
        @Index(name = "idx_price_negotiation_renter_created", columnList = "renter_id, created_at"),
        @Index(name = "idx_price_negotiation_response_status", columnList = "status, respond_by")
})
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PriceNegotiation extends BaseEntity {

    @Id
    @Column(length = 36, updatable = false)
    private String id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "listing_id", nullable = false)
    private Listing listing;

    @Column(name = "owner_id", nullable = false, length = 36)
    private String ownerId;

    @Column(name = "renter_id", nullable = false, length = 36)
    private String renterId;

    @Column(name = "proposed_amount", nullable = false, precision = 18, scale = 2)
    private BigDecimal proposedAmount;

    @Column(name = "listing_price_at_request", nullable = false, precision = 18, scale = 2)
    private BigDecimal listingPriceAtRequest;

    @Column(length = 300)
    private String message;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    private PriceNegotiationStatus status;

    @Column(name = "reject_reason", length = 500)
    private String rejectReason;

    @Column(name = "respond_by", nullable = false)
    private Instant respondBy;

    @Column(name = "responded_at")
    private Instant respondedAt;

    @Version
    private Long version;
}
