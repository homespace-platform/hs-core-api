package com.hs.contract.model;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.Getter;
import lombok.Setter;
import java.time.Instant;
import java.time.LocalDate;

/** Changes are serialized by the parent contract lock. Null on pre-existing contracts. */
@Embeddable @Getter @Setter
public class LeaseManagement {
    private Long managementRevision;
    private String managementRequest;
    private String managementRequester;
    private Instant managementRespondBy;
    private Instant managementRemindedAt;
    private Instant managementActivityAt;
    private Instant inactivityWarningAt;
    private String pauseMode;
    private LocalDate pauseFrom;
    private LocalDate resumeFrom;
    private Integer pauseIndex;
    private Integer resumeIndex;
    @Column(columnDefinition="text") private String skippedPeriods;
    @Column(precision=15,scale=3) private java.math.BigDecimal restartElectricity;
    @Column(precision=15,scale=3) private java.math.BigDecimal restartWater;
    private String winnerComplaintId;
    private String leaseWinner;
    private String winnerChoice;
    private Instant winnerChoiceAt;
    private String decisionRefundId;
    private Instant decisionHandoverAt;
    @Column(columnDefinition="text") private String managementHistory;

    public long revision() { return managementRevision == null ? 0 : managementRevision; }

    public void record(String action, String actor, Instant now) {
        managementRevision = revision() + 1;
        managementHistory = (managementHistory == null ? "" : managementHistory) +
                managementRevision + " " + now + " " + actor + " " + action + "\n";
    }

    public boolean paused(LocalDate day) {
        return pauseFrom != null && !day.isBefore(pauseFrom) && (resumeFrom == null || day.isBefore(resumeFrom));
    }

    public boolean skips(int index) {
        return (pauseIndex != null && index >= pauseIndex && (resumeIndex == null || index < resumeIndex))
                || (skippedPeriods != null && skippedPeriods.contains("," + index + ","));
    }

    public void clearRequest() {
        managementRequest = null;
        managementRequester = null;
        managementRespondBy = null;
        managementRemindedAt = null;
    }

    public void archivePause() {
        if (pauseIndex == null || resumeIndex == null) return;
        var periods = new StringBuilder(skippedPeriods == null ? "," : skippedPeriods);
        for (int i = pauseIndex; i < resumeIndex; i++) periods.append(i).append(',');
        skippedPeriods = periods.toString();
        pauseIndex = resumeIndex = null;
        pauseFrom = resumeFrom = null;
        pauseMode = null;
    }
}
