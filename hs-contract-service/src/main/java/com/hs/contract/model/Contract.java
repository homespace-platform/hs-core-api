package com.hs.contract.model;

import com.hs.common.persistence.BaseEntity;
import com.hs.contract.model.constant.ContractStatus;
import com.hs.contract.model.constant.ContractPaymentStatus;
import jakarta.persistence.*;
import lombok.*;

import java.util.ArrayList;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "contracts", indexes = {
        @Index(name = "idx_contract_number", columnList = "contract_number", unique = true),
        @Index(name = "idx_contract_rental_request", columnList = "rental_request_id"),
        @Index(name = "idx_contract_landlord_status", columnList = "landlord_id, status"),
        @Index(name = "idx_contract_tenant_status", columnList = "tenant_id, status"),
        @Index(name = "idx_contract_branch", columnList = "branch_id")
})
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Contract extends BaseEntity {

    @Embedded
    @com.fasterxml.jackson.annotation.JsonIgnore
    private LeaseManagement management;

    public LeaseManagement managementState() {
        return management == null ? new LeaseManagement() : management;
    }

    @Id
    @Column(length = 36, updatable = false)
    private String id;

    @Column(name = "contract_number", nullable = false, length = 64, unique = true)
    private String contractNumber;

    @Column(name = "rental_request_id", nullable = false, length = 36)
    private String rentalRequestId;

    @Column(name = "listing_id", nullable = false, length = 36)
    private String listingId;

    @Column(name = "branch_id", length = 36)
    private String branchId;

    @Column(name = "landlord_id", nullable = false, length = 36)
    private String landlordId;

    @Column(name = "tenant_id", nullable = false, length = 36)
    private String tenantId;

    @Column(name = "template_id", nullable = false, length = 36)
    private String templateId;

    @Column(name = "template_version_id", nullable = false, length = 36)
    private String templateVersionId;

    @Column(name = "current_revision_id", length = 36)
    private String currentRevisionId;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private ContractStatus status = ContractStatus.DRAFT;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "payment_status", length = 20)
    private ContractPaymentStatus paymentStatus = ContractPaymentStatus.UNPAID;

    @Column(name = "rental_payment_id", length = 36)
    private String rentalPaymentId;

    @Column(name = "paid_at")
    private Instant paidAt;

    @Column(name = "landlord_confirmed_at")
    private Instant landlordConfirmedAt;

    /** Business-clock deadline starts only once the landlord supplies their signed document. */
    private Instant tenantSigningDueAt;

    @Column(name = "signed_at")
    private Instant signedAt;

    /** Linked signing document; billing and deposit stay on the root contract. */
    @Column(name = "parent_contract_id", length = 36)
    private String parentContractId;
    /** Null on legacy contracts/renewals; AMENDMENT explicitly selects the appendix workflow. */
    @Column(name = "agreement_kind", length = 20)
    private String agreementKind;
    @Column(name = "effective_lease_months")
    private Integer effectiveLeaseMonths;
    /** Deduplicate the renewal-window notice by the effective operational end, without changing signed terms. */
    private java.time.LocalDate renewalReminderEndExclusive;

    /** Separately accepted early-exit agreement; original signed lease dates stay immutable. */
    private java.time.LocalDate agreedEarlyEndExclusive;
    private Integer agreedEarlyBillingMonths;
    @Column(length=64) private String mutualTerminationWorkflowId;

    @Column(name = "termination_proposal_invoice_id", length = 36)
    private String terminationProposalInvoiceId;
    @Column(name = "termination_proposed_at")
    private Instant terminationProposedAt;
    @Column(name = "termination_accepted_at")
    private Instant terminationAcceptedAt;
    @Column(name = "termination_declined_at")
    private Instant terminationDeclinedAt;
    @Column(name = "termination_cancelled_at")
    private Instant terminationCancelledAt;
    @Column(name = "termination_completed_at")
    private Instant terminationCompletedAt;
    @Column(name = "termination_forced_at")
    private Instant terminationForcedAt;
    /** Versioned overdue notices; signed documents and older bilateral decisions remain immutable. */
    @Column(name = "unilateral_termination_snapshot", columnDefinition = "TEXT")
    private String unilateralTerminationSnapshot;

    @Builder.Default
    @OneToMany(mappedBy = "contract", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("revisionNumber DESC")
    private List<ContractRevision> revisions = new ArrayList<>();

    @PrePersist
    public void prePersist() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        if (status == null) {
            status = ContractStatus.DRAFT;
        }
        if (paymentStatus == null) {
            paymentStatus = ContractPaymentStatus.UNPAID;
        }
    }
}
