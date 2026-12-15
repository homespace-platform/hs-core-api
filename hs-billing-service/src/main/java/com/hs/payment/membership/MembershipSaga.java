package com.hs.payment.membership;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "membership_payment_sagas",
        indexes = {@Index(name = "idx_membership_saga_due", columnList = "next_attempt_at"),
                   @Index(name = "idx_membership_saga_order", columnList = "order_id,state")},
        uniqueConstraints = {
            @UniqueConstraint(name = "uq_membership_saga_tx", columnNames = {"provider","transaction_no"}),
            @UniqueConstraint(name = "uq_membership_saga_refund", columnNames = {"provider","refund_reference"})
        })
@Getter
@NoArgsConstructor
public class MembershipSaga {
    public enum State { VERIFIED, ACTIVATED, COMPLETED, COMPENSATING, REFUND_PENDING, REFUND_RECORDED, COMPENSATED }

    @Id @Column(length = 36) private String id;
    @Column(name = "order_id", nullable = false, length = 32) private String orderId;
    @Column(name = "owner_id", nullable = false, length = 36) private String ownerId;
    @Column(nullable = false, length = 8) private String provider;
    @Column(name = "transaction_no", nullable = false, length = 64) private String transactionNo;
    @Column(name = "amount_vnd", nullable = false) private int amountVnd;
    @Column(name = "payment_id", length = 66) private String paymentId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 24) private State state;
    @Column(name = "refund_reference", length = 100) private String refundReference;
    @Column(name = "notification_event_id", unique = true, length = 36) private String notificationEventId;
    // Updated only by the receipt handler. Financial transitions must never overwrite a concurrent receipt.
    @Column(name = "notification_stored_at", updatable = false) private Instant notificationStoredAt;
    @Column(nullable = false) private int attempts;
    @Column(name = "next_attempt_at") private Instant nextAttemptAt;
    @Column(name = "created_at", nullable = false) private Instant createdAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;

    MembershipSaga(MembershipOrder order, String transactionNo, String paymentId) {
        id = UUID.randomUUID().toString();
        orderId = order.getId();
        ownerId = order.getOwnerId();
        provider = order.getProvider().name();
        amountVnd = order.getAmountVnd();
        this.transactionNo = transactionNo;
        this.paymentId = paymentId;
        createdAt = Instant.now();
        advance(State.VERIFIED);
    }

    boolean matches(MembershipOrder order, String quoteId) {
        return orderId.equals(order.getId()) && ownerId.equals(order.getOwnerId())
                && provider.equals(order.getProvider().name()) && amountVnd == order.getAmountVnd()
                && Objects.equals(paymentId, quoteId);
    }

    void trackNotification(String eventId) {
        notificationEventId = eventId;
    }

    void advance(State next) {
        state = next;
        attempts = 0;
        updatedAt = Instant.now();
        nextAttemptAt = switch (next) {
            case VERIFIED, ACTIVATED, COMPENSATING, REFUND_RECORDED -> updatedAt.plusSeconds(30);
            default -> null;
        };
    }

    void recordRefund(String reference) {
        refundReference = reference;
        advance(State.REFUND_RECORDED);
    }

    void defer() {
        updatedAt = Instant.now();
        attempts++;
        nextAttemptAt = attempts >= 8 ? null : updatedAt.plusSeconds(Math.min(900, 15L << attempts));
    }
}
