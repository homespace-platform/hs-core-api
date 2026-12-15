package com.hs.listing.model;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "listing_reports", indexes = {
        @Index(name = "idx_listing_report_queue", columnList = "decision, reported_at"),
        @Index(name = "idx_listing_report_sender", columnList = "listing_id, reporter_id, decision")
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ListingReport {
    public enum Decision { DISMISS, VIOLATION }

    @Id @Column(length = 36)
    private String id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "listing_id", nullable = false)
    private Listing listing;
    @Column(name = "reporter_id", nullable = false)
    private String reporterId;
    @Column(nullable = false, length = 1000)
    private String reason;
    @Column(name = "reported_at", nullable = false)
    private Instant reportedAt;

    @Enumerated(EnumType.STRING)
    private Decision decision;
    @Column(name = "decision_note", length = 1000)
    private String decisionNote;
    @Column(name = "decided_by")
    private String decidedBy;
    @Column(name = "decided_at")
    private Instant decidedAt;

    public ListingReport(Listing listing, String reporterId, String reason) {
        this.id = UUID.randomUUID().toString();
        this.listing = listing;
        this.reporterId = reporterId;
        this.reason = reason;
        this.reportedAt = Instant.now();
    }

    public void decide(Decision decision, String note, String adminId) {
        this.decision = decision;
        this.decisionNote = note;
        this.decidedBy = adminId;
        this.decidedAt = Instant.now();
    }
}
