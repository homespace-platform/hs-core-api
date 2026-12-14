package com.hs.payment.service;
import com.hs.payment.model.PaymentRequest;
import com.hs.payment.model.constant.PaymentType;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
public final class PaymentTimePolicy {
    private PaymentTimePolicy() {}
    // PostgreSQL stores microseconds. Distinguish a new report even when the billing clock is paused.
    static Instant reportTime(PaymentRequest payment, Instant now) {
        Instant previous = payment.getPayerReportedAt();
        Instant stamp = now.truncatedTo(ChronoUnit.MICROS);
        return previous == null || stamp.isAfter(previous) ? stamp : previous.plus(1, ChronoUnit.MICROS);
    }
    public static final java.util.Set<PaymentType> BILLING_TYPES=java.util.Set.of(PaymentType.INITIAL,PaymentType.RESERVATION_DEPOSIT,
        PaymentType.INITIAL_PAYMENT_REFUND,PaymentType.MONTHLY_RENT,PaymentType.DEPOSIT_REFUND,PaymentType.DEPOSIT_ADJUSTMENT);
    public static boolean usesBillingTime(PaymentRequest p) {
        return p.getType()!=null && BILLING_TYPES.contains(p.getType())
                || p.getType()==PaymentType.OTHER_CHARGE && p.getContractId()!=null;
    }
}
