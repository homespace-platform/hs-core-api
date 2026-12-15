package com.hs.payment.receipt;

import com.hs.payment.model.constant.PaymentMethod;
import java.math.BigDecimal;
import java.time.Instant;

public record PaymentReceiptView(
    String id,
    String paymentId,
    String receiptNumber,
    String title,
    String kind,
    BigDecimal totalAmount,
    String currency,
    Instant issuedAt,
    String payerName,
    String payeeName,
    String contractNumber,
    String propertyAddress,
    String periodLabel,
    String transferReference,
    PaymentReceipt.PdfStatus pdfStatus,
    String snapshotHash,
    PaymentMethod paymentMethod) {
  public PaymentReceiptView(String id, String paymentId, String receiptNumber, String title, String kind,
      BigDecimal totalAmount, String currency, Instant issuedAt, String payerName, String payeeName,
      String contractNumber, String propertyAddress, String periodLabel, String transferReference,
      PaymentReceipt.PdfStatus pdfStatus, String snapshotHash) {
    this(id, paymentId, receiptNumber, title, kind, totalAmount, currency, issuedAt, payerName, payeeName,
        contractNumber, propertyAddress, periodLabel, transferReference, pdfStatus, snapshotHash, PaymentMethod.BANK_TRANSFER);
  }
}
