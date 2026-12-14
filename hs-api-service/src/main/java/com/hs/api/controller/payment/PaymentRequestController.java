package com.hs.api.controller.payment;

import com.hs.api.profile.RequiresCompleteProfile;
import com.hs.common.advice.entity.AppException;
import com.hs.common.advice.entity.enums.ErrorCode;
import com.hs.common.context.UserContext;
import com.hs.common.context.UserContextHolder;
import com.hs.common.dto.ApiResponse;
import com.hs.payment.dto.*;
import com.hs.payment.service.PaymentRequestService;
import com.hs.contract.service.MonthlyBillingService;
import com.hs.payment.model.constant.PaymentType;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;

@RestController
@RequestMapping("/payment-requests")
@RequiredArgsConstructor
public class PaymentRequestController {

    private final PaymentRequestService paymentRequestService;
    private final MonthlyBillingService monthlyBillingService;

    private String requireUserId() {
        UserContext ctx = UserContextHolder.get();
        if (ctx == null || ctx.userId() == null || ctx.userId().isBlank()) {
            throw new AppException(ErrorCode.UNAUTHENTICATED);
        }
        return ctx.userId();
    }

    @GetMapping("/{id}")
    public ApiResponse<PaymentRequestResponse> getPaymentRequest(@PathVariable String id) {
        String actorId = requireUserId();
        syncInvoice(id, actorId);
        return ApiResponse.<PaymentRequestResponse>builder()
                .result(paymentRequestService.getPaymentRequest(id, actorId))
                .build();
    }

    @GetMapping("/mine")
    public ApiResponse<List<PaymentRequestResponse>> getMyPaymentRequests() {
        String actorId = requireUserId();
        return ApiResponse.<List<PaymentRequestResponse>>builder()
                .result(paymentRequestService.getMyPaymentRequests(actorId))
                .build();
    }

    @GetMapping("/contracts/{contractId}")
    public ApiResponse<List<PaymentRequestResponse>> getContractPayments(@PathVariable String contractId) {
        return ApiResponse.<List<PaymentRequestResponse>>builder()
                .result(paymentRequestService.getContractPaymentRequests(contractId, requireUserId()))
                .build();
    }

    @PostMapping("/{id}/report-transfer")
    public ApiResponse<PaymentRequestResponse> reportTransfer(
            @PathVariable String id,
            @RequestBody @Valid ReportTransferRequest request) {
        String actorId = requireUserId();
        syncInvoice(id, actorId);
        return ApiResponse.<PaymentRequestResponse>builder()
                .message("Đã ghi nhận khai báo chuyển khoản. Đang chờ người nhận xác nhận.")
                .result(paymentRequestService.reportTransfer(id, actorId, request))
                .build();
    }

    private void syncInvoice(String id, String actorId) {
        PaymentRequestResponse payment = paymentRequestService.getPaymentRequest(id, actorId);
        if (payment.type() == PaymentType.MONTHLY_RENT && payment.contractId() != null)
            monthlyBillingService.syncContract(payment.contractId());
    }

    @PostMapping("/{id}/report-cash")
    public ApiResponse<PaymentRequestResponse> reportCash(@PathVariable String id,
            @RequestBody @Valid PaymentHandoverRequest request) {
        String actorId = requireUserId();
        syncInvoice(id, actorId);
        return ApiResponse.<PaymentRequestResponse>builder()
                .message("Đã báo giao tiền mặt. Đang chờ người nhận xác nhận.")
                .result(paymentRequestService.reportCash(id, actorId, request))
                .build();
    }

    @PostMapping("/{id}/confirm-direct")
    public ApiResponse<PaymentRequestResponse> confirmDirect(@PathVariable String id,
            @RequestBody @Valid PaymentHandoverRequest request) {
        String actorId = requireUserId();
        syncInvoice(id, actorId);
        return ApiResponse.<PaymentRequestResponse>builder()
                .message("Bạn đã xác nhận nhận đủ tiền.")
                .result(paymentRequestService.confirmDirect(id, actorId, request))
                .build();
    }

    @PostMapping("/{id}/confirm-receipt")
    public ApiResponse<PaymentRequestResponse> confirmReceipt(@PathVariable String id,
            @RequestParam(required = false) Instant expectedPayerReportedAt) {
        String actorId = requireUserId();
        return ApiResponse.<PaymentRequestResponse>builder()
                .message("Bạn đã xác nhận nhận đủ tiền.")
                .result(paymentRequestService.confirmReceipt(id, actorId, expectedPayerReportedAt))
                .build();
    }

    @PostMapping("/{id}/reject-receipt")
    public ApiResponse<PaymentRequestResponse> rejectReceipt(
            @PathVariable String id,
            @RequestParam(required = false) Instant expectedPayerReportedAt,
            @RequestBody @Valid RejectReceiptRequest request) {
        String actorId = requireUserId();
        return ApiResponse.<PaymentRequestResponse>builder()
                .message("Đã từ chối xác nhận thanh toán.")
                .result(paymentRequestService.rejectReceipt(id, actorId, request, expectedPayerReportedAt))
                .build();
    }

    @GetMapping("/{id}/events")
    public ApiResponse<List<PaymentEventResponse>> getEvents(@PathVariable String id) {
        String actorId = requireUserId();
        return ApiResponse.<List<PaymentEventResponse>>builder()
                .result(paymentRequestService.getEvents(id, actorId))
                .build();
    }
}
