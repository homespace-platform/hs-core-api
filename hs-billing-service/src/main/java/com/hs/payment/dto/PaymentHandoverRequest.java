package com.hs.payment.dto;

import com.hs.payment.model.constant.PaymentMethod;
import java.math.BigDecimal;
import java.time.Instant;

/** Method is implicit for cash reports and mandatory on direct confirmation. */
public record PaymentHandoverRequest(
        BigDecimal expectedAmount, Instant handedAt, String proofStorageId, String note, PaymentMethod paymentMethod
) {}
