package com.hs.api.controller.payment;

import com.hs.common.advice.entity.AppException;
import com.hs.common.context.*;
import com.hs.contract.service.MonthlyBillingService;
import com.hs.payment.dto.*;
import com.hs.payment.model.constant.*;
import com.hs.payment.service.PaymentRequestService;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentHandoverControllerTest {
    private final PaymentRequestService payments = mock(PaymentRequestService.class);
    private final MonthlyBillingService bills = mock(MonthlyBillingService.class);
    private final PaymentRequestController controller = new PaymentRequestController(payments, bills);
    private final PaymentHandoverRequest request =
            new PaymentHandoverRequest(BigDecimal.TEN, Instant.now(), null, null, PaymentMethod.CASH);

    @AfterEach void cleanup() { UserContextHolder.clear(); }

    @Test void noAnonymousActions() {
        assertThrows(AppException.class, () -> controller.reportCash("id", request));
        assertThrows(AppException.class, () -> controller.confirmDirect("id", request));
        verifyNoInteractions(payments, bills);
    }

    @Test void decisionsPreserveTheReviewedReportTimestampAndIdentity() {
        var reportedAt=Instant.parse("2026-12-14T11:12:13.123456Z");
        var rejection=new RejectReceiptRequest("Chưa nhận");
        UserContextHolder.set(new UserContext("recipient", null));
        controller.confirmReceipt("id", reportedAt);
        controller.rejectReceipt("id", reportedAt, rejection);
        verify(payments).confirmReceipt("id","recipient",reportedAt);
        verify(payments).rejectReceipt("id","recipient",rejection,reportedAt);
    }

    @Test void refreshBillingBeforeConfirmingOrReportingWithAuthenticatedIdentity() {
        var monthly = PaymentRequestResponse.builder().type(PaymentType.MONTHLY_RENT).contractId("lease").build();
        when(payments.getPaymentRequest(eq("id"), anyString())).thenReturn(monthly);
        UserContextHolder.set(new UserContext("payer", null));
        controller.reportCash("id", request);
        UserContextHolder.set(new UserContext("recipient", null));
        controller.confirmDirect("id", request);
        var order = inOrder(payments, bills);
        order.verify(bills).syncContract("lease");
        order.verify(payments).reportCash("id", "payer", request);
        order.verify(bills).syncContract("lease");
        order.verify(payments).confirmDirect("id", "recipient", request);
    }
}
