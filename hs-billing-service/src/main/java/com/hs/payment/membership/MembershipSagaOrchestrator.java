package com.hs.payment.membership;

import com.hs.common.advice.entity.AppException;
import com.hs.listing.membership.MembershipService;
import com.hs.payment.advice.PaymentErrorCode;
import com.hs.payment.repository.EthPaymentQuoteRepository;
import com.hs.payment.service.PaymentProviderClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

import static com.hs.payment.membership.MembershipSaga.State.*;

@Service
@Slf4j
@RequiredArgsConstructor
@Transactional(propagation = Propagation.NEVER)
public class MembershipSagaOrchestrator {
    private final MembershipSagaRepository sagas;
    private final MembershipOrderRepository orders;
    private final MembershipOverpaymentRepository overpayments;
    private final EthPaymentQuoteRepository quotes;
    private final MembershipService memberships;
    private final MembershipPaymentApplier applier;
    private final PaymentProviderClient payment;
    private final TransactionTemplate tx;

    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public void requireUnsettled(String orderId) {
        if (sagas.existsByOrderIdAndState(orderId, VERIFIED))
            throw new AppException(PaymentErrorCode.MEMBERSHIP_PAYMENT_PROCESSING);
    }

    /** Only after provider authentication, order/amount checks and (for ETH) chain verification. */
    public void verified(MembershipOrder order, String transactionNo, String paymentId) {
        var saga = tx.execute(status -> {
            memberships.lockOwner(order.getOwnerId());
            var candidate = new MembershipSaga(order, transactionNo, paymentId);
            sagas.start(candidate);
            var saved = sagas.findByProviderAndTransactionNo(candidate.getProvider(), transactionNo).orElseThrow();
            if (!saved.matches(order, paymentId)) throw conflict();
            return saved;
        });
        resume(saga);
    }

    @Scheduled(fixedDelay = 15000, initialDelay = 15000)
    public void recover() {
        for (var saga : sagas.findTop20ByNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(Instant.now())) {
            try {
                resume(saga);
            } catch (RuntimeException failure) {
                log.warn("Membership saga recovery deferred id={} error={}", saga.getId(), failure.getClass().getSimpleName());
            }
        }
    }

    public MembershipSaga retry(String id) {
        var saga = sagas.findById(id).orElseThrow(MembershipSagaOrchestrator::conflict);
        return resume(saga);
    }

    // Each remote call is outside the local transaction. A lost response replays the same command.
    private MembershipSaga resume(MembershipSaga saga) {
        if (saga.getState() == VERIFIED) saga = step(saga, "RESERVED");
        return switch (saga.getState()) {
            case ACTIVATED -> step(saga, "APPLIED");
            case COMPENSATING -> step(saga, "REFUND_REQUIRED");
            case REFUND_RECORDED -> step(saga, "REFUNDED");
            default -> saga;
        };
    }

    private MembershipSaga step(MembershipSaga snapshot, String command) {
        var expected = snapshot.getState();
        try {
            payment.settle(new PaymentProviderClient.Settlement(snapshot.getId(), snapshot.getProvider(),
                    snapshot.getTransactionNo(), snapshot.getOrderId(), snapshot.getAmountVnd(), command));
            return tx.execute(status -> {
                var saga = sagas.lockById(snapshot.getId()).orElseThrow();
                if (saga.getState() != expected) return saga;
                switch (expected) {
                    case VERIFIED -> activate(saga);
                    case ACTIVATED -> saga.advance(COMPLETED);
                    case COMPENSATING -> saga.advance(REFUND_PENDING);
                    case REFUND_RECORDED -> saga.advance(COMPENSATED);
                    default -> throw conflict();
                }
                return saga;
            });
        } catch (RuntimeException failure) {
            var current = tx.execute(status -> {
                var row = sagas.lockById(snapshot.getId()).orElseThrow();
                if (row.getState() == expected && row.getAttempts() == snapshot.getAttempts()) row.defer();
                return row;
            });
            if (current.getState() != expected) return current;
            log.warn("Membership saga deferred id={} state={} failures={} error={}", current.getId(),
                    expected, current.getAttempts(), failure.getClass().getSimpleName());
            // An acknowledgement failure must not turn a committed activation into a failed purchase.
            if (expected == VERIFIED) throw failure;
            return current;
        }
    }

    private void activate(MembershipSaga saga) {
        memberships.lockOwner(saga.getOwnerId());
        var order = orders.lockById(saga.getOrderId()).orElseThrow(MembershipSagaOrchestrator::conflict);
        if (!saga.matches(order, saga.getPaymentId())) throw conflict();
        var transactionNo = saga.getTransactionNo();
        if (order.getProvider() == MembershipOrder.Provider.ETH) {
            var quote = quotes.findByIdForUpdate(saga.getPaymentId()).orElseThrow(MembershipSagaOrchestrator::conflict);
            var hash = "0x" + transactionNo;
            if (!order.getId().equals(quote.getOrderId()) || quote.getAmountVnd().intValueExact() != order.getAmountVnd()
                    || quote.getConfirmedAt() != null || quotes.existsByTransactionHash(hash)) throw conflict();
            quote.setTransactionHash(hash);
            quote.setConfirmedAt(Instant.now());
            quotes.save(quote);
        }
        saga.trackNotification(applier.apply(order, transactionNo));
        saga.advance(order.getStatus() == MembershipOrder.Status.PAID && transactionNo.equals(order.getTransactionNo())
                ? ACTIVATED : COMPENSATING);
    }

    /** Records an already executed external refund. No funds are transferred by this method. */
    public MembershipSaga confirmRefund(String id, String reference, String adminId) {
        var saved = tx.execute(status -> {
            var saga = sagas.lockById(id).orElseThrow(MembershipSagaOrchestrator::conflict);
            if ((saga.getState() == REFUND_RECORDED || saga.getState() == COMPENSATED)
                    && reference.equals(saga.getRefundReference())) return saga;
            if (saga.getState() != REFUND_PENDING || reference == null || reference.isBlank()
                    || reference.equalsIgnoreCase(saga.getTransactionNo())
                    || reference.equalsIgnoreCase("0x" + saga.getTransactionNo())) throw conflict();
            var refund = overpayments.findByProviderAndTransactionNo(
                    MembershipOrder.Provider.valueOf(saga.getProvider()), saga.getTransactionNo())
                    .orElseThrow(MembershipSagaOrchestrator::conflict);
            if (refund.getStatus() != MembershipOverpayment.Status.REFUND_PENDING
                    || !saga.getOrderId().equals(refund.getOrderId()) || !saga.getOwnerId().equals(refund.getOwnerId())
                    || saga.getAmountVnd() != refund.getAmountVnd()) throw conflict();
            refund.setStatus(MembershipOverpayment.Status.REFUNDED);
            refund.setRefundedAt(Instant.now());
            refund.setRefundedBy(adminId);
            refund.setNote(reference);
            saga.recordRefund(reference);
            return saga;
        });
        return resume(saved);
    }

    private static AppException conflict() {
        return new AppException(PaymentErrorCode.MEMBERSHIP_SAGA_CONFLICT);
    }
}
