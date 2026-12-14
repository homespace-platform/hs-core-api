package com.hs.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.hs.common.advice.entity.AppException;
import com.hs.common.time.BillingTime;
import com.hs.payment.advice.PaymentErrorCode;
import com.hs.payment.dto.*;
import com.hs.payment.model.*;
import com.hs.payment.model.constant.*;
import com.hs.payment.repository.*;
import com.hs.payment.service.qr.VietQrProvider;
import com.hs.storage.model.StorageObject;
import com.hs.storage.model.constant.StoragePurpose;
import com.hs.storage.model.constant.StorageStatus;
import com.hs.storage.model.constant.StorageVisibility;
import com.hs.storage.repository.StorageObjectRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentRequestService {
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;

    private final PaymentRequestRepository paymentRequestRepository;
    private final PaymentLineItemRepository paymentLineItemRepository;
    private final PaymentEvidenceRepository paymentEvidenceRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final DepositRecordRepository depositRecordRepository;
    private final BankAccountService bankAccountService;
    private final VietQrProvider vietQrProvider;
    private final TransferReferenceGenerator transferReferenceGenerator;
    private final ObjectMapper objectMapper;
    private final StorageObjectRepository storageObjectRepository;
    private final PaymentProofUploadSessionService proofUploadSessionService;
    private final BillingTime billingTime;
    private final com.hs.payment.notification.PaymentNotificationWriter notifications;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.hs.payment.receipt.PaymentReceiptService receiptService;

    @Value("${homespace.payment.confirmation-window-hours:24}")
    private long confirmationWindowHours = 24;

    @Value("${homespace.payment.contract-due-hours:48}")
    private long contractDueHours = 48;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.hs.listing.repository.RentalRequestRepository rentalRequests;

    public Instant businessNow() { return billingTime == null ? Instant.now() : billingTime.now(); }

    public static boolean isOnboarding(PaymentRequest p) {
        return p.getType()==PaymentType.INITIAL || p.getType()==PaymentType.RESERVATION_DEPOSIT;
    }

    /** Also called by mobile upload: UI countdowns never grant authority to pay. */
    public void validateTransferWindow(PaymentRequest p) {
        if (!isOnboarding(p)) return;
        Instant now=businessNow();
        if (p.getOpensAt()!=null && now.isBefore(p.getOpensAt()))
            throw new AppException(PaymentErrorCode.PAYMENT_HOLD_EXPIRED,"Chưa đến ngày thanh toán tiền thuê tháng đầu.");
        if (p.getDueAt()!=null && !now.isBefore(p.getDueAt()))
            throw new AppException(PaymentErrorCode.PAYMENT_HOLD_EXPIRED,"Đã hết hạn thanh toán. Nếu đã giao tiền, hãy liên hệ bên nhận hoặc yêu cầu hỗ trợ.");
        if (rentalRequests!=null) {
            var rental=rentalRequests.findById(p.getRentalRequestId()).orElseThrow();
            if (rental.getStatus()!=com.hs.listing.model.constant.RentalRequestStatus.ACCEPTED)
                throw new AppException(PaymentErrorCode.INVALID_PAYMENT_STATUS);
            if(rental.getCancellationRequestedAt()!=null)
                throw new AppException(PaymentErrorCode.INVALID_PAYMENT_STATUS,"Hồ sơ đang chờ quyết định hủy.");
        }
    }

    private void lockRentalForPayment(String id) {
        if(rentalRequests==null)return;
        var p=paymentRequestRepository.findById(id).orElseThrow(()->new AppException(PaymentErrorCode.PAYMENT_REQUEST_NOT_FOUND));
        if(isOnboarding(p) || (p.getType()==PaymentType.INITIAL_PAYMENT_REFUND && p.getRentalRequestId()!=null)) {
            var rental=rentalRequests.findById(p.getRentalRequestId()).orElseThrow();
            entityManager.refresh(rental,jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        }
    }

    private PaymentRequest lockTransferAction(String id) {
        lockRentalForPayment(id);
        var payment=paymentRequestRepository.findById(id).orElseThrow(()->new AppException(PaymentErrorCode.PAYMENT_REQUEST_NOT_FOUND));
        // Refresh-with-lock also replaces the version in an already managed entity before checking status.
        entityManager.refresh(payment,jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        return payment;
    }

    @Transactional
    public PaymentRequest createDeposit(com.hs.listing.model.RentalRequest r, Instant due) {
        return createOnboarding(r.getId(),r.getListing().getId(),r.getRenterId(),r.getOwnerId(),
            BigDecimal.ZERO,r.getDepositAmount(),r.getCostBreakdownSnapshot(),r.getExcludedChargesSnapshot(),due,
            PaymentType.RESERVATION_DEPOSIT,null,false);
    }

    @Transactional
    public PaymentRequest createFirstRent(com.hs.listing.model.RentalRequest r, Instant opens, Instant due) {
        return createOnboarding(r.getId(),r.getListing().getId(),r.getRenterId(),r.getOwnerId(),
            r.getEffectiveMonthlyRent()!=null?r.getEffectiveMonthlyRent():r.getMonthlyRentPrice(),BigDecimal.ZERO,
            r.getCostBreakdownSnapshot(),r.getExcludedChargesSnapshot(),due,PaymentType.INITIAL,opens,true);
    }

    @Transactional
    public PaymentRequest createInitialPayment(
            String rentalRequestId,
            String listingId,
            String payerId,
            String payeeId,
            BigDecimal monthlyRent,
            BigDecimal depositAmount,
            String breakdownSnapshot,
            String excludedChargesSnapshot,
            Instant holdExpiresAt
    ) {
        return createOnboarding(rentalRequestId,listingId,payerId,payeeId,monthlyRent,depositAmount,
                breakdownSnapshot,excludedChargesSnapshot,holdExpiresAt,PaymentType.INITIAL,null,false);
    }

    private PaymentRequest createOnboarding(String rentalRequestId,String listingId,String payerId,String payeeId,
            BigDecimal monthlyRent,BigDecimal depositAmount,String breakdownSnapshot,String excludedChargesSnapshot,
            Instant holdExpiresAt,PaymentType type,Instant opensAt,boolean notifyPayerOnCreate) {
        Optional<PaymentRequest> existing = paymentRequestRepository.findByRentalRequestIdAndType(rentalRequestId,type);
        if (existing.isPresent()) {
            return existing.get();
        }

        BigDecimal totalAmount = (monthlyRent != null ? monthlyRent : BigDecimal.ZERO)
                .add(depositAmount != null ? depositAmount : BigDecimal.ZERO);

        // Validate bank accounts of both parties
        BankAccount payeeAccount = bankAccountService.getDefaultIncomingAccount(payeeId);
        BankAccount payerAccount = bankAccountService.getDefaultRefundAccount(payerId);

        String ref = transferReferenceGenerator.generateUniqueReference();

        // Generate VietQR for tenant to transfer directly to landlord's incoming bank account
        String qrUrl = totalAmount.signum()==0 ? "" : vietQrProvider.generateQrImageUrl(
                payeeAccount.getBankBin(),
                payeeAccount.getAccountNumber(),
                payeeAccount.getAccountHolderName(),
                totalAmount,
                ref
        );

        String payeeSnapshotJson = toJson(new BankAccountSnapshotDto(
                payeeAccount.getBankBin(),
                payeeAccount.getBankCode(),
                payeeAccount.getBankName(),
                payeeAccount.getAccountNumber(),
                payeeAccount.getAccountHolderName()
        ));

        String payerSnapshotJson = toJson(new BankAccountSnapshotDto(
                payerAccount.getBankBin(),
                payerAccount.getBankCode(),
                payerAccount.getBankName(),
                payerAccount.getAccountNumber(),
                payerAccount.getAccountHolderName()
        ));

        PaymentRequest payment = PaymentRequest.builder()
                .rentalRequestId(rentalRequestId)
                .listingId(listingId)
                .payerId(payerId)
                .payeeId(payeeId)
                .type(type)
                .onboardingKey(rentalRequestId+":"+type.name())
                .direction(PaymentDirection.TENANT_TO_LANDLORD)
                .status(totalAmount.signum()==0 ? PaymentStatus.CONFIRMED : PaymentStatus.AWAITING_TRANSFER)
                .confirmedAt(totalAmount.signum()==0 ? businessNow() : null)
                .opensAt(opensAt)
                .currency("VND")
                .totalAmount(totalAmount)
                .transferReference(ref)
                .payerBankAccountSnapshot(payerSnapshotJson)
                .payeeBankAccountSnapshot(payeeSnapshotJson)
                .breakdownSnapshot(breakdownSnapshot)
                .excludedChargesSnapshot(excludedChargesSnapshot)
                .qrProvider("VIETQR_QUICK_LINK")
                .qrImageUrl(qrUrl)
                .dueAt(holdExpiresAt)
                .build();

        PaymentRequest saved = paymentRequestRepository.save(payment);

        // Save line items
        int sort = 0;
        if (monthlyRent != null && monthlyRent.compareTo(BigDecimal.ZERO) > 0) {
            paymentLineItemRepository.save(PaymentLineItem.builder()
                    .paymentRequestId(saved.getId())
                    .type("RENT")
                    .displayName("Tiền thuê kỳ đầu")
                    .amount(monthlyRent)
                    .quantity(1)
                    .unitPrice(monthlyRent)
                    .sortOrder(sort++)
                    .build());
        }
        if (depositAmount != null && depositAmount.compareTo(BigDecimal.ZERO) > 0) {
            paymentLineItemRepository.save(PaymentLineItem.builder()
                    .paymentRequestId(saved.getId())
                    .type("DEPOSIT")
                    .displayName("Tiền đặt cọc")
                    .amount(depositAmount)
                    .quantity(1)
                    .unitPrice(depositAmount)
                    .sortOrder(sort++)
                    .build());
        }

        // A zero deposit is a recorded exemption, never a zero-value bank transfer.
        if (depositAmount != null && (type==PaymentType.RESERVATION_DEPOSIT
                || type==PaymentType.INITIAL && paymentRequestRepository.findByRentalRequestIdAndType(rentalRequestId,PaymentType.RESERVATION_DEPOSIT).isEmpty())) {
            DepositRecord depositRecord = DepositRecord.builder()
                    .rentalRequestId(rentalRequestId)
                    .initialPaymentRequestId(saved.getId())
                    .landlordId(payeeId)
                    .tenantId(payerId)
                    .originalAmount(depositAmount)
                    .heldAmount(BigDecimal.ZERO)
                    .refundableAmount(depositAmount)
                    .status(depositAmount.signum()==0?DepositStatus.HELD:DepositStatus.PENDING)
                    .build();
            depositRecordRepository.save(depositRecord);
        }

        recordEvent(saved.getId(), PaymentEventType.CREATED, null, saved.getStatus(),
                payeeId, "LANDLORD", totalAmount.signum()==0?"Ghi nhận miễn thanh toán; không phát sinh chuyển khoản":"Tạo yêu cầu thanh toán "+type.name(), null);

        // Only the delayed first-rent call site: accept-time rows are announced by the rental notice, waivers are silent.
        if (notifyPayerOnCreate && totalAmount.signum() > 0)
            notifications.enqueue(saved, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_REQUEST_CREATED, saved.getPayerId());
        log.info("Created {} PaymentRequest [{}] ref=[{}] for rentalRequest [{}]",
                type, saved.getId(), ref, rentalRequestId);
        return saved;
    }

    /** One direct-transfer request per immutable issued invoice. */
    @Transactional
    public PaymentRequest createContractSettlement(String contractId,String rentalId,String listingId,String payerId,String payeeId,
            BigDecimal amount,Instant dueAt,boolean refund,String description) {
        if(amount==null || amount.signum()<=0 || amount.stripTrailingZeros().scale()>2 || dueAt==null) throw new IllegalArgumentException("Invalid settlement");
        PaymentType type=refund?PaymentType.DEPOSIT_REFUND:PaymentType.OTHER_CHARGE;
        Optional<PaymentRequest> existing=paymentRequestRepository.findByContractIdAndType(contractId,type);
        if(existing.isPresent()) {
            PaymentRequest old=existing.get();
            if(!payerId.equals(old.getPayerId()) || !payeeId.equals(old.getPayeeId()) || old.getTotalAmount().compareTo(amount)!=0)
                throw new IllegalStateException("Settlement already frozen");
            return old;
        }
        BankAccount bank=refund?bankAccountService.getDefaultRefundAccount(payeeId):bankAccountService.getDefaultIncomingAccount(payeeId);
        String reference=transferReferenceGenerator.generateUniqueReference();
        PaymentRequest payment=paymentRequestRepository.save(PaymentRequest.builder().contractId(contractId).rentalRequestId(rentalId).listingId(listingId)
                .payerId(payerId).payeeId(payeeId).type(type).direction(refund?PaymentDirection.LANDLORD_TO_TENANT:PaymentDirection.TENANT_TO_LANDLORD)
                .status(PaymentStatus.AWAITING_TRANSFER).currency("VND").totalAmount(amount).transferReference(reference).dueAt(dueAt)
                .payeeBankAccountSnapshot(toJson(new BankAccountSnapshotDto(bank.getBankBin(),bank.getBankCode(),bank.getBankName(),bank.getAccountNumber(),bank.getAccountHolderName())))
                .qrProvider("VIETQR_QUICK_LINK").qrImageUrl(vietQrProvider.generateQrImageUrl(bank.getBankBin(),bank.getAccountNumber(),bank.getAccountHolderName(),amount,reference))
                .build());
        paymentLineItemRepository.save(PaymentLineItem.builder().paymentRequestId(payment.getId()).type(type.name()).displayName(description)
                .quantity(1).unitPrice(amount).amount(amount).calculationDescription("Nghĩa vụ theo hồ sơ quyết toán hợp đồng").sortOrder(0).build());
        recordEvent(payment.getId(),PaymentEventType.CREATED,null,PaymentStatus.AWAITING_TRANSFER,"SYSTEM","SYSTEM",description,null);
        notifications.enqueue(payment,com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_REQUEST_CREATED,payment.getPayerId());
        return payment;
    }

    /** Separate, idempotent delta obligation. Creating/signing an appendix is not receipt confirmation. */
    public void validateDepositAdjustmentRecipient(String payeeId,boolean refund) {
        if(refund)bankAccountService.getDefaultRefundAccount(payeeId);else bankAccountService.getDefaultIncomingAccount(payeeId);
    }

    @Transactional public PaymentRequest createDepositAdjustment(String amendmentId,String contractId,String rentalId,String listingId,
            String landlordId,String tenantId,BigDecimal delta,Instant dueAt) {
        if(delta==null || delta.signum()==0 || delta.stripTrailingZeros().scale()>0 || delta.abs().compareTo(new BigDecimal("1000000000"))>0)throw new IllegalArgumentException("Invalid deposit delta");
        var existing=paymentRequestRepository.findByInvoiceId(amendmentId);
        if(existing.isPresent()) {
            var p=existing.get();
            if(p.getType()!=PaymentType.DEPOSIT_ADJUSTMENT || !contractId.equals(p.getContractId()) || p.getTotalAmount().compareTo(delta.abs())!=0
                    || (p.getDirection()==PaymentDirection.TENANT_TO_LANDLORD)!=(delta.signum()>0))throw new IllegalStateException("Deposit adjustment already frozen");
            return p;
        }
        boolean refund=delta.signum()<0;String payee=refund?tenantId:landlordId;
        BankAccount bank=refund?bankAccountService.getDefaultRefundAccount(payee):bankAccountService.getDefaultIncomingAccount(payee);
        String reference=transferReferenceGenerator.generateUniqueReference();
        String description=refund?"Hoàn chênh lệch cọc theo phụ lục":"Nộp bổ sung cọc theo phụ lục";
        var payment=paymentRequestRepository.save(PaymentRequest.builder().invoiceId(amendmentId).contractId(contractId).rentalRequestId(rentalId).listingId(listingId)
                .payerId(refund?landlordId:tenantId).payeeId(payee).type(PaymentType.DEPOSIT_ADJUSTMENT)
                .direction(refund?PaymentDirection.LANDLORD_TO_TENANT:PaymentDirection.TENANT_TO_LANDLORD).status(PaymentStatus.AWAITING_TRANSFER)
                .currency("VND").totalAmount(delta.abs()).transferReference(reference).dueAt(dueAt)
                .payeeBankAccountSnapshot(toJson(new BankAccountSnapshotDto(bank.getBankBin(),bank.getBankCode(),bank.getBankName(),bank.getAccountNumber(),bank.getAccountHolderName())))
                .qrProvider("VIETQR_QUICK_LINK").qrImageUrl(vietQrProvider.generateQrImageUrl(bank.getBankBin(),bank.getAccountNumber(),bank.getAccountHolderName(),delta.abs(),reference)).build());
        paymentLineItemRepository.save(PaymentLineItem.builder().paymentRequestId(payment.getId()).type("DEPOSIT_ADJUSTMENT").displayName(description)
                .quantity(1).unitPrice(delta.abs()).amount(delta.abs()).calculationDescription("Phần chênh lệch cọc; không thu lại toàn bộ cọc").sortOrder(0).build());
        recordEvent(payment.getId(),PaymentEventType.CREATED,null,PaymentStatus.AWAITING_TRANSFER,"SYSTEM","SYSTEM",description,null);
        notifications.enqueue(payment,com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_REQUEST_CREATED,payment.getPayerId());
        return payment;
    }

    /** Caller holds the owning root and then the payment lock, and has verified their stored party/rental linkage. */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void syncContractObligationDeadline(PaymentRequest p,Instant now) {
        if(p.getContractId()==null || !Set.of(PaymentType.DEPOSIT_ADJUSTMENT,PaymentType.INITIAL_PAYMENT_REFUND).contains(p.getType())
                || p.getDueAt()==null || !now.isAfter(p.getDueAt())
                || p.getStatus()!=PaymentStatus.AWAITING_TRANSFER && p.getStatus()!=PaymentStatus.REJECTED || blocked(p)) return;
        boolean alreadyOverdue=paymentEventRepository.existsByPaymentRequestIdAndEventType(p.getId(),PaymentEventType.OVERDUE);
        PaymentStatus before=p.getStatus();p.setStatus(PaymentStatus.OVERDUE);paymentRequestRepository.save(p);
        recordEvent(p.getId(),PaymentEventType.OVERDUE,before,PaymentStatus.OVERDUE,"SYSTEM","SYSTEM","Khoản nghĩa vụ theo hợp đồng đã quá hạn; cần đối soát trạng thái hiện tại",null);
        if(!alreadyOverdue)notifications.enqueue(p,com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_OBLIGATION_OVERDUE,p.getPayerId());
    }

    @Transactional public void syncContractSettlementDeadline(String id,Instant now) {
        PaymentRequest p=paymentRequestRepository.findByIdForUpdate(id).orElseThrow();
        if((p.getType()==PaymentType.DEPOSIT_REFUND || p.getType()==PaymentType.DEPOSIT_ADJUSTMENT || p.getType()==PaymentType.OTHER_CHARGE && p.getContractId()!=null)
                && p.getDueAt()!=null && now.isAfter(p.getDueAt())
                && (p.getStatus()==PaymentStatus.AWAITING_TRANSFER || p.getStatus()==PaymentStatus.REJECTED) && !blocked(p)) {
            PaymentStatus before=p.getStatus(); p.setStatus(PaymentStatus.OVERDUE); paymentRequestRepository.save(p);
            recordEvent(id,PaymentEventType.OVERDUE,before,PaymentStatus.OVERDUE,"SYSTEM","SYSTEM","Khoản quyết toán/hoàn cọc quá hạn, nghĩa vụ thanh toán vẫn còn",null);
        }
    }

    @Transactional
    public PaymentRequest createMonthlyPayment(String invoiceId, String contractId,
            String rentalRequestId, String listingId, String payerId, String payeeId,
            BigDecimal totalAmount, String breakdownSnapshot, Instant dueAt) {
        if (totalAmount == null || totalAmount.signum() <= 0) {
            throw new IllegalArgumentException("A monthly payment must have a positive amount");
        }
        Optional<PaymentRequest> existing = paymentRequestRepository.findByInvoiceId(invoiceId);
        if (existing.isPresent()) return existing.get();

        BankAccount payeeAccount = bankAccountService.getDefaultIncomingAccount(payeeId);
        String reference = transferReferenceGenerator.generateUniqueReference();
        PaymentRequest payment = paymentRequestRepository.save(PaymentRequest.builder()
                .invoiceId(invoiceId).contractId(contractId).rentalRequestId(rentalRequestId)
                .listingId(listingId).payerId(payerId).payeeId(payeeId)
                .type(PaymentType.MONTHLY_RENT).direction(PaymentDirection.TENANT_TO_LANDLORD)
                .status(PaymentStatus.AWAITING_TRANSFER).currency("VND")
                .totalAmount(totalAmount).transferReference(reference)
                .payeeBankAccountSnapshot(toJson(new BankAccountSnapshotDto(
                        payeeAccount.getBankBin(), payeeAccount.getBankCode(), payeeAccount.getBankName(),
                        payeeAccount.getAccountNumber(), payeeAccount.getAccountHolderName())))
                .breakdownSnapshot(breakdownSnapshot).dueAt(dueAt)
                .qrProvider("VIETQR_QUICK_LINK")
                .qrImageUrl(vietQrProvider.generateQrImageUrl(payeeAccount.getBankBin(),
                        payeeAccount.getAccountNumber(), payeeAccount.getAccountHolderName(), totalAmount, reference))
                .build());
        try {
            List<Map<String, Object>> rows = objectMapper.readValue(breakdownSnapshot,
                    new TypeReference<List<Map<String, Object>>>() {});
            int sort = 0;
            for (Map<String, Object> row : rows) {
                BigDecimal amount = new BigDecimal(String.valueOf(row.get("amount")));
                paymentLineItemRepository.save(PaymentLineItem.builder()
                        .paymentRequestId(payment.getId())
                        .type(String.valueOf(row.get("type")))
                        .displayName(String.valueOf(row.get("description")))
                        .amount(amount)
                        .quantity(1)
                        .unitPrice(amount)
                        .calculationDescription(row.get("quantity") + " × " + row.get("unitPrice"))
                        .sortOrder(sort++).build());
            }
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid monthly invoice line item snapshot", ex);
        }
        recordEvent(payment.getId(), PaymentEventType.CREATED, null,
                PaymentStatus.AWAITING_TRANSFER, "SYSTEM", "SYSTEM", "Tạo thanh toán hóa đơn tháng", null);
        return payment;
    }

    /** Re-price only an unreported monthly transfer. The same reference is retained and QR is regenerated. */
    @Transactional
    public boolean increaseMonthlyPayment(String invoiceId, BigDecimal newTotal, String breakdownSnapshot) {
        PaymentRequest found = paymentRequestRepository.findByInvoiceId(invoiceId).orElse(null);
        if (found == null) return false;
        PaymentRequest payment = paymentRequestRepository.findByIdForUpdate(found.getId()).orElse(null);
        if (payment == null || payment.getType() != PaymentType.MONTHLY_RENT
                || !List.of(PaymentStatus.AWAITING_TRANSFER, PaymentStatus.OVERDUE,
                        PaymentStatus.REJECTED).contains(payment.getStatus())) return false;
        if (newTotal == null || newTotal.compareTo(payment.getTotalAmount()) <= 0 || blocked(payment)) return false;
        try {
            BankAccountSnapshotDto bank = objectMapper.readValue(payment.getPayeeBankAccountSnapshot(),
                    BankAccountSnapshotDto.class);
            List<Map<String, Object>> rows = objectMapper.readValue(breakdownSnapshot,
                    new TypeReference<List<Map<String, Object>>>() {});
            paymentLineItemRepository.deleteAll(paymentLineItemRepository
                    .findByPaymentRequestIdOrderBySortOrderAsc(payment.getId()));
            int sort = 0;
            for (Map<String, Object> row : rows) {
                BigDecimal amount = new BigDecimal(String.valueOf(row.get("amount")));
                paymentLineItemRepository.save(PaymentLineItem.builder()
                        .paymentRequestId(payment.getId()).type(String.valueOf(row.get("type")))
                        .displayName(String.valueOf(row.get("description")))
                        .amount(amount).quantity(1).unitPrice(amount)
                        .calculationDescription(row.get("quantity") + " × " + row.get("unitPrice"))
                        .sortOrder(sort++).build());
            }
            BigDecimal previous = payment.getTotalAmount();
            payment.setTotalAmount(newTotal);
            payment.setBreakdownSnapshot(breakdownSnapshot);
            payment.setQrImageUrl(vietQrProvider.generateQrImageUrl(bank.bankBin(), bank.accountNumber(),
                    bank.accountHolderName(), newTotal, payment.getTransferReference()));
            paymentRequestRepository.save(payment);
            recordEvent(payment.getId(), PaymentEventType.AMOUNT_ADJUSTED,
                    payment.getStatus(), payment.getStatus(), "SYSTEM", "SYSTEM",
                    "Phí chậm thanh toán: " + previous + " -> " + newTotal, null);
            return true;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Cannot adjust monthly payment", ex);
        }
    }

    /** Retire the old QR before carrying its full balance to the next invoice. */
    @Transactional
    public void cancelMonthlyForRollover(String invoiceId) {
        PaymentRequest found = paymentRequestRepository.findByInvoiceId(invoiceId)
                .orElseThrow(() -> new IllegalStateException("Monthly payment missing for rollover"));
        PaymentRequest payment = paymentRequestRepository.findByIdForUpdate(found.getId())
                .orElseThrow(() -> new IllegalStateException("Monthly payment missing for rollover"));
        if (payment.getType() != PaymentType.MONTHLY_RENT || !List.of(
                PaymentStatus.AWAITING_TRANSFER, PaymentStatus.OVERDUE, PaymentStatus.REJECTED)
                .contains(payment.getStatus()) || blocked(payment))
            throw new IllegalStateException("Monthly payment cannot be rolled over while under review or settled");
        PaymentStatus old = payment.getStatus();
        payment.setStatus(PaymentStatus.CANCELLED);
        payment.setCancelledAt(billingTime.now());
        payment.setCancelledReason("Công nợ đã chuyển sang hóa đơn kỳ kế tiếp");
        payment.setQrImageUrl(null);
        paymentRequestRepository.save(payment);
        recordEvent(payment.getId(), PaymentEventType.CANCELLED, old, PaymentStatus.CANCELLED,
                "SYSTEM", "SYSTEM", payment.getCancelledReason(), null);
    }

    @Transactional
    public PaymentRequestResponse reportCash(String id, String actorId, PaymentHandoverRequest request) {
        PaymentRequest p = lockTransferAction(id);
        if (!p.getPayerId().equals(actorId)) throw new AppException(PaymentErrorCode.PAYMENT_REQUEST_FORBIDDEN);
        validateHandover(p, request, false);
        if (p.getStatus() == PaymentStatus.TRANSFER_REPORTED && p.getPaymentMethod() == PaymentMethod.CASH)
            return toResponse(p, actorId);
        String proof = prepareHandover(p, actorId, request, PaymentMethod.CASH);
        return reportLocked(p, actorId, proof);
    }

    /** Only the recipient can acknowledge an unreported payment. Never impersonate the payer. */
    @Transactional
    public PaymentRequestResponse confirmDirect(String id, String actorId, PaymentHandoverRequest request) {
        PaymentRequest p = lockTransferAction(id);
        if (!p.getPayeeId().equals(actorId)) throw new AppException(PaymentErrorCode.PAYMENT_REQUEST_FORBIDDEN);
        validateHandover(p, request, true);
        if (p.getStatus() == PaymentStatus.CONFIRMED && p.getPayerReportedAt() == null
                && p.getPaymentMethod() == request.paymentMethod() && p.getHandedAt() != null)
            return toResponse(p, actorId);
        String proof = prepareHandover(p, actorId, request, request.paymentMethod());
        saveEvidence(p, actorId, proof, p.getHandedAt());
        return confirmDirectLocked(p, actorId);
    }

    /** Caller holds the rental and payment locks and has audited the late review. */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void confirmLateReceipt(PaymentRequest p, String actorId, PaymentMethod method) {
        if (!p.getPayeeId().equals(actorId)) throw new AppException(PaymentErrorCode.PAYMENT_REQUEST_FORBIDDEN);
        if (method == null) throw new AppException(PaymentErrorCode.PAYMENT_HANDOVER_INVALID);
        if (!isOnboarding(p) || Boolean.FALSE.equals(p.getActive()) ||
                !(p.getStatus() == PaymentStatus.REJECTED || p.getStatus() == PaymentStatus.AWAITING_TRANSFER
                  && p.getDueAt() != null && !businessNow().isBefore(p.getDueAt())))
            throw new AppException(PaymentErrorCode.INVALID_PAYMENT_STATUS);
        requireUnblocked(p);
        p.recordHandover(method, null, null, null);
        confirmDirectLocked(p, actorId);
    }

    private PaymentRequestResponse confirmDirectLocked(PaymentRequest p, String actorId) {
        p.setPayerReportedAt(null);
        p.setConfirmationDueAt(null);
        p.setRejectedAt(null);
        p.setRejectedReason(null);
        return confirmLocked(p, actorId, p.getDirection() == PaymentDirection.LANDLORD_TO_TENANT ? "TENANT" : "LANDLORD",
                p.getPaymentMethod() == PaymentMethod.CASH ? "Bên nhận chủ động xác nhận đã nhận đủ tiền mặt"
                        : "Bên nhận chủ động xác nhận đã nhận đủ tiền chuyển khoản");
    }

    private void validateHandover(PaymentRequest p, PaymentHandoverRequest r, boolean direct) {
        if (r == null || r.handedAt() == null || r.handedAt().isBefore(Instant.EPOCH)
                || r.handedAt().isAfter(Instant.now().plusSeconds(120))
                || r.note() != null && r.note().length() > 500
                || direct && r.paymentMethod() == null
                || !direct && r.paymentMethod() == PaymentMethod.BANK_TRANSFER)
            throw new AppException(PaymentErrorCode.PAYMENT_HANDOVER_INVALID);
        if (r.expectedAmount() == null || r.expectedAmount().signum() <= 0
                || r.expectedAmount().compareTo(p.getTotalAmount()) != 0)
            throw new AppException(PaymentErrorCode.PAYMENT_AMOUNT_CHANGED);
    }

    private boolean acceptsReport(PaymentRequest p) {
        return p.getStatus() == PaymentStatus.AWAITING_TRANSFER || p.getStatus() == PaymentStatus.REJECTED
                || PaymentTimePolicy.usesBillingTime(p) && p.getStatus() == PaymentStatus.OVERDUE;
    }

    public boolean blocked(PaymentRequest p) {
        return disputeCases != null && disputeCases.existsBlockingPayment(p.getRentalRequestId(), p.getId());
    }

    public record DisputePeriod(Instant openedAt, Instant resolvedAt) {}

    public List<DisputePeriod> paymentDisputes(String paymentId) {
        var cases = disputeCases.findByDisputedPaymentIdOrderByOpenedAtAsc(paymentId);
        if (cases.isEmpty()) return List.of();
        var transitions = disputeCases.paymentRoundTransitions(paymentId).stream()
                .collect(Collectors.groupingBy(DisputeCaseEvent::getCaseId));
        var periods = new ArrayList<DisputePeriod>();
        for (var dispute : cases) {
            if (dispute.getResolvedAt() == null) continue; // Active complaints already freeze billing.
            Instant start = dispute.getOpenedAt();
            Instant closed = null;
            // Only split on a recorded close/reopen pair. Older cases may have no events.
            for (var event : transitions.getOrDefault(dispute.getId(), List.of())) {
                if (!"REOPEN".equals(event.getAction())) {
                    closed = event.getOccurredAt();
                } else if (closed != null) {
                    periods.add(new DisputePeriod(start, closed));
                    start = event.getOccurredAt();
                    closed = null;
                }
            }
            periods.add(new DisputePeriod(start, dispute.getResolvedAt()));
        }
        periods.sort(Comparator.comparing(DisputePeriod::openedAt));
        return periods;
    }

    private void requireUnblocked(PaymentRequest p) {
        if (blocked(p)) throw new AppException(PaymentErrorCode.PAYMENT_BLOCKED);
    }

    private String prepareHandover(PaymentRequest p, String actorId, PaymentHandoverRequest r, PaymentMethod method) {
        requireUnblocked(p);
        if (!acceptsReport(p) || Boolean.FALSE.equals(p.getActive()))
            throw new AppException(PaymentErrorCode.INVALID_PAYMENT_STATUS);
        validateTransferWindow(p);
        String proof = r.proofStorageId() == null || r.proofStorageId().isBlank() ? null : r.proofStorageId().trim();
        if (proof != null && !validProof(p, actorId, proof)) throw new AppException(PaymentErrorCode.PAYMENT_PROOF_INVALID);
        p.recordHandover(method, r.handedAt(), r.note() == null || r.note().isBlank() ? null : r.note().trim(), proof);
        return proof;
    }

    private boolean validProof(PaymentRequest p, String actorId, String proof) {
        return storageObjectRepository.findById(proof).filter(o -> actorId.equals(o.getOwnerId())
                && !Boolean.FALSE.equals(o.getActive()) && o.getStatus() == StorageStatus.READY
                && o.getPurpose() == StoragePurpose.PAYMENT_PROOF && o.getVisibility() == StorageVisibility.PRIVATE
                && "PAYMENT_REQUEST".equalsIgnoreCase(o.getReferenceType()) && p.getId().equals(o.getReferenceId())).isPresent();
    }

    private boolean canHandOver(PaymentRequest p) {
        if (!acceptsReport(p) || Boolean.FALSE.equals(p.getActive()) || p.getTotalAmount() == null
                || p.getTotalAmount().signum() <= 0) return false;
        try {
            validateTransferWindow(p);
            return true;
        } catch (AppException | java.util.NoSuchElementException unavailable) {
            return false;
        }
    }

    @Transactional
    public PaymentRequestResponse reportTransfer(String paymentRequestId, String actorId, ReportTransferRequest request) {
        PaymentRequest payment = lockTransferAction(paymentRequestId);

        if (!actorId.equals(payment.getPayerId())) {
            throw new AppException(PaymentErrorCode.PAYMENT_REQUEST_FORBIDDEN);
        }

        if (payment.getStatus() == PaymentStatus.CONFIRMED) {
            throw new AppException(PaymentErrorCode.PAYMENT_ALREADY_CONFIRMED);
        }

        if (payment.getStatus() == PaymentStatus.TRANSFER_REPORTED) {
            if (payment.getPaymentMethod() != PaymentMethod.BANK_TRANSFER)
                throw new AppException(PaymentErrorCode.INVALID_PAYMENT_STATUS);
            // Idempotent return
            return toResponse(payment, actorId);
        }

        requireUnblocked(payment);
        if (!acceptsReport(payment) || Boolean.FALSE.equals(payment.getActive())) {
            throw new AppException(PaymentErrorCode.INVALID_PAYMENT_STATUS);
        }
        if (PaymentTimePolicy.usesBillingTime(payment) && !isOnboarding(payment)
                && (request == null || request.expectedAmount() == null
                || request.expectedAmount().compareTo(payment.getTotalAmount()) != 0)) {
            throw new AppException(PaymentErrorCode.MONTHLY_AMOUNT_CHANGED);
        }

        validateTransferWindow(payment);
        // Chấp nhận 1 trong 2 nguồn chứng từ: mobile session hoặc web proofStorageId
        String proofStorageId;
        if (request != null && request.evidenceUploadSessionId() != null && !request.evidenceUploadSessionId().isBlank()) {
            proofStorageId = proofUploadSessionService.consumeSession(
                    request.evidenceUploadSessionId().trim(),
                    payment.getId(),
                    actorId
            );
        } else if (request != null && request.proofStorageId() != null && !request.proofStorageId().isBlank()) {
            proofStorageId = request.proofStorageId().trim();

            // Kiểm tra tính hợp lệ của file chứng từ nếu storageObjectRepository có sẵn
            if (storageObjectRepository != null) {
                StorageObject storageObj = storageObjectRepository.findById(proofStorageId)
                        .orElseThrow(() -> new AppException(PaymentErrorCode.PAYMENT_PROOF_INVALID));

                if (!actorId.equals(storageObj.getOwnerId())) {
                    log.warn("Actor [{}] tried to use storage object [{}] owned by [{}]",
                            actorId, proofStorageId, storageObj.getOwnerId());
                    throw new AppException(PaymentErrorCode.PAYMENT_PROOF_INVALID);
                }
                if (storageObj.getStatus() != StorageStatus.READY) {
                    log.warn("Storage object [{}] is not READY (status={})", proofStorageId, storageObj.getStatus());
                    throw new AppException(PaymentErrorCode.PAYMENT_PROOF_INVALID);
                }
                if (storageObj.getVisibility() != StorageVisibility.PRIVATE) {
                    log.warn("Storage object [{}] is not PRIVATE (visibility={})", proofStorageId, storageObj.getVisibility());
                    throw new AppException(PaymentErrorCode.PAYMENT_PROOF_INVALID);
                }
                if (storageObj.getPurpose() != null && storageObj.getPurpose() != StoragePurpose.PAYMENT_PROOF) {
                    log.warn("Storage object [{}] purpose [{}] is not PAYMENT_PROOF", proofStorageId, storageObj.getPurpose());
                    throw new AppException(PaymentErrorCode.PAYMENT_PROOF_INVALID);
                }
                if (storageObj.getReferenceType() != null && !storageObj.getReferenceType().isBlank()
                        && !"PAYMENT_REQUEST".equalsIgnoreCase(storageObj.getReferenceType())) {
                    log.warn("Storage object [{}] referenceType [{}] is not PAYMENT_REQUEST", proofStorageId, storageObj.getReferenceType());
                    throw new AppException(PaymentErrorCode.PAYMENT_PROOF_INVALID);
                }
                if (storageObj.getReferenceId() != null
                        && !storageObj.getReferenceId().isBlank()
                        && !payment.getId().equals(storageObj.getReferenceId())
                        && !payment.getRentalRequestId().equals(storageObj.getReferenceId())) {
                    log.warn("Storage object [{}] referenceId [{}] does not match payment [{}] or rentalRequest [{}]",
                            proofStorageId, storageObj.getReferenceId(), payment.getId(), payment.getRentalRequestId());
                    throw new AppException(PaymentErrorCode.PAYMENT_PROOF_INVALID);
                }
            }
        } else {
            throw new AppException(PaymentErrorCode.PAYMENT_PROOF_REQUIRED);
        }

        payment.recordHandover(PaymentMethod.BANK_TRANSFER, null, null, null);
        return reportLocked(payment, actorId, proofStorageId);
    }

    private void saveEvidence(PaymentRequest payment, String actorId, String proof, Instant when) {
        if (proof == null) return;
        paymentEvidenceRepository.save(PaymentEvidence.builder()
                .paymentRequestId(payment.getId())
                .uploadedBy(actorId)
                .storageObjectId(proof)
                .declaredTransferTime(when)
                .note(payment.getPaymentNote())
                .build());
    }

    private String handoverAudit(PaymentRequest payment) {
        if (payment.getHandedAt() == null) return null;
        return toJson(Map.of("paymentMethod", payment.getPaymentMethod(), "handedAt", payment.getHandedAt().toString(),
                "note", payment.getPaymentNote() == null ? "" : payment.getPaymentNote()));
    }

    private PaymentRequestResponse reportLocked(PaymentRequest payment, String actorId, String proofStorageId) {
        PaymentStatus oldStatus = payment.getStatus();
        Instant now = PaymentTimePolicy.reportTime(payment, PaymentTimePolicy.usesBillingTime(payment) ? businessNow() : Instant.now());

        payment.setStatus(PaymentStatus.TRANSFER_REPORTED);
        payment.setPayerReportedAt(now);
        payment.setConfirmationDueAt(now.plus(Duration.ofHours(confirmationWindowHours)));
        if (payment.getRejectedAt() != null || payment.getRejectedReason() != null) {
            payment.setRejectedAt(null);
            payment.setRejectedReason(null);
        }

        saveEvidence(payment, actorId, proofStorageId, payment.getHandedAt() == null ? now : payment.getHandedAt());

        PaymentRequest saved = paymentRequestRepository.save(payment);

        recordEvent(saved.getId(), PaymentEventType.TRANSFER_REPORTED, oldStatus, PaymentStatus.TRANSFER_REPORTED,
                actorId, payment.getDirection()==PaymentDirection.LANDLORD_TO_TENANT?"LANDLORD":"TENANT",
                payment.getPaymentMethod() == PaymentMethod.CASH ? "Bên trả báo đã giao tiền mặt"
                        : "Bên trả đã gửi chứng từ chuyển khoản.", handoverAudit(payment));
        if(payment.getType()==PaymentType.DEPOSIT_REFUND) depositRecordRepository.findByRefundPaymentRequestId(saved.getId()).ifPresent(d->{
            d.setStatus(DepositStatus.REFUND_REPORTED); depositRecordRepository.save(d);
        });

        notifications.enqueue(saved, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_TRANSFER_REPORTED, saved.getPayeeId());
        log.info("Payment [{}] reported via [{}]", payment.getId(), payment.getPaymentMethod());
        return toResponse(saved, actorId);
    }

    @Transactional
    public PaymentRequestResponse confirmReceipt(String paymentRequestId, String actorId) {
        return confirmReceipt(paymentRequestId, actorId, null);
    }

    private void requireCurrentReport(PaymentRequest p, Instant expected) {
        requireUnblocked(p);
        // Old clients cannot distinguish a replacement report from the original one.
        if (expected != null ? !expected.equals(p.getPayerReportedAt())
                : paymentEventRepository.existsByPaymentRequestIdAndEventType(p.getId(), PaymentEventType.RECEIPT_REJECTED))
            throw new AppException(PaymentErrorCode.PAYMENT_REPORT_CHANGED);
    }

    @Transactional
    public PaymentRequestResponse confirmReceipt(String paymentRequestId, String actorId, Instant expectedPayerReportedAt) {
        PaymentRequest payment = lockTransferAction(paymentRequestId);

        if (!actorId.equals(payment.getPayeeId())) {
            throw new AppException(PaymentErrorCode.PAYMENT_REQUEST_FORBIDDEN);
        }

        if (payment.getStatus() == PaymentStatus.CONFIRMED) {
            if(receiptService!=null)receiptService.capture(payment);
            publishOnboardingReceipt(payment);
            return toResponse(payment, actorId);
        }

        if (payment.getStatus() != PaymentStatus.TRANSFER_REPORTED) {
            throw new AppException(PaymentErrorCode.INVALID_PAYMENT_STATUS);
        }
        requireCurrentReport(payment, expectedPayerReportedAt);
        return confirmLocked(payment, actorId,
                payment.getDirection()==PaymentDirection.LANDLORD_TO_TENANT?"TENANT":"LANDLORD",
                payment.getDirection()==PaymentDirection.LANDLORD_TO_TENANT?"Người thuê xác nhận đã nhận tiền hoàn":"Chủ nhà xác nhận đã nhận đủ tiền");
    }

    static final Set<PaymentType> AUTO_CONFIRMABLE_REFUNDS = Set.of(PaymentType.INITIAL_PAYMENT_REFUND, PaymentType.DEPOSIT_REFUND);
    static final String AUTO_CONFIRM_REASON = "Hệ thống tự xác nhận vì người nhận không phản hồi sau thời hạn";

    /**
     * Owner-approved exception to "never mark money received for a party": a landlord→tenant refund that was reported
     * with proof and left unanswered by the tenant past the window is confirmed by the SYSTEM, with the same effects
     * as a manual confirmation. Never when the tenant rejected it or a complaint is open on the rental.
     */
    @Transactional
    public boolean autoConfirmStaleRefund(String paymentRequestId, Duration window, Duration lead) {
        PaymentRequest payment = lockTransferAction(paymentRequestId);
        if (payment.getStatus() != PaymentStatus.TRANSFER_REPORTED || !AUTO_CONFIRMABLE_REFUNDS.contains(payment.getType())
                || payment.getDirection() != PaymentDirection.LANDLORD_TO_TENANT || payment.getPayerReportedAt() == null) return false;
        Instant now = PaymentTimePolicy.usesBillingTime(payment) ? businessNow() : Instant.now();
        if (now.isBefore(payment.getPayerReportedAt().plus(window))) return false;
        if (!allowsAutomaticConfirmation(payment)) return false;
        if (!warnedAtLeast(payment, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_REFUND_AUTO_CONFIRM_SOON,
                payment.getPayerReportedAt().toString(), now, lead)) return false;
        confirmLocked(payment, "SYSTEM", "SYSTEM", AUTO_CONFIRM_REASON);
        // confirmLocked tells the payer; the tenant (payee) did not act, so tell them the system confirmed on their behalf.
        notifications.enqueue(payment, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_RECEIPT_AUTO_CONFIRMED, payment.getPayeeId());
        return true;
    }

    /**
     * Warns the tenant once per report, from {@code lead} before the window ends (an already overdue backlog row is
     * warned too), that an unanswered landlord refund will be auto-confirmed. Same eligibility as
     * {@link #autoConfirmStaleRefund}; changes no payment state.
     */
    @Transactional
    public boolean warnRefundAutoConfirmSoon(String paymentRequestId, Duration window, Duration lead) {
        PaymentRequest payment = lockTransferAction(paymentRequestId);
        if (payment.getStatus() != PaymentStatus.TRANSFER_REPORTED || !AUTO_CONFIRMABLE_REFUNDS.contains(payment.getType())
                || payment.getDirection() != PaymentDirection.LANDLORD_TO_TENANT || payment.getPayerReportedAt() == null) return false;
        Instant now = PaymentTimePolicy.usesBillingTime(payment) ? businessNow() : Instant.now();
        Instant autoAt = payment.getPayerReportedAt().plus(window);
        if (now.isBefore(autoAt.minus(lead))) return false;
        remindManualCash(payment, now, autoAt);
        if (!allowsAutomaticConfirmation(payment)) return false;
        return notifications.enqueueOnce(payment, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_REFUND_AUTO_CONFIRM_SOON,
                payment.getPayeeId(), payment.getPayerReportedAt().toString());
    }

    /** A system confirmation needs its warning on record for at least {@code lead}, so nobody is confirmed unwarned (e.g. backlog right after deploy). */
    private boolean warnedAtLeast(PaymentRequest p, com.hs.payment.notification.PaymentNotificationWriter.Event warning,
                                  String dedupeKey, Instant clock, Duration lead) {
        return notifications.onceCreatedAt(p, warning, dedupeKey).map(at -> !clock.isBefore(at.plus(lead))).orElse(false);
    }

    static final String RECEIPT_AUTO_CONFIRM_REASON = "Hệ thống tự xác nhận vì bên nhận không phản hồi quá hạn";

    private void remindManualCash(PaymentRequest p, Instant clock, Instant deadline) {
        if (p.getStatus()!=PaymentStatus.TRANSFER_REPORTED || p.getPaymentMethod()!=PaymentMethod.CASH
                || p.getCashProofStorageId()!=null || deadline==null || clock.isBefore(deadline) || blocked(p)) return;
        notifications.enqueueOnce(p, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_CASH_RECEIPT_NEEDED,
                p.getPayeeId(), deadline.toString());
    }

    // A rejected transfer's proof never qualifies a new cash report.
    private boolean allowsAutomaticConfirmation(PaymentRequest p) {
        if (blocked(p)) return false;
        if (disputeCases != null && disputeCases.hasAdminDecisionSince(p.getId(),
                p.getPayerReportedAt() == null ? Instant.EPOCH : p.getPayerReportedAt())) return false;
        return p.getPaymentMethod() != PaymentMethod.CASH || p.getCashProofStorageId() != null
                && validProof(p, p.getPayerId(), p.getCashProofStorageId());
    }

    private boolean receiptAutoConfirmable(PaymentRequest p) {
        return p.getStatus() == PaymentStatus.TRANSFER_REPORTED && p.getConfirmationDueAt() != null
                && !AUTO_CONFIRMABLE_REFUNDS.contains(p.getType())
                && allowsAutomaticConfirmation(p);
    }

    /**
     * Owner rule: a receiver who stays silent past {@code confirmationDueAt} is treated as having received the money.
     * Same lock order and {@link #confirmLocked} as a manual confirmation, so every downstream effect is identical.
     * Rejected payments, open complaints, not-yet-due rows and rows whose AUTO_CONFIRM_SOON warning is missing or
     * younger than {@code lead} are never touched; a second call is a no-op.
     */
    @Transactional
    public boolean autoConfirmOverdueReceipt(String paymentRequestId, Instant now, Duration lead) {
        PaymentRequest payment = lockTransferAction(paymentRequestId);
        if (!receiptAutoConfirmable(payment)) return false;
        Instant clock = PaymentTimePolicy.usesBillingTime(payment) ? businessNow() : now;
        if (clock.isBefore(payment.getConfirmationDueAt())) return false;
        if (!warnedAtLeast(payment, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_RECEIPT_AUTO_CONFIRM_SOON,
                payment.getConfirmationDueAt().toString(), clock, lead)) return false;
        confirmLocked(payment, "SYSTEM", "SYSTEM", RECEIPT_AUTO_CONFIRM_REASON);
        // The payer already got PAYMENT_RECEIPT_CONFIRMED from confirmLocked; tell the silent receiver it happened.
        notifications.enqueue(payment, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_RECEIPT_AUTO_CONFIRMED, payment.getPayeeId());
        return true;
    }

    /** Warns the payee once per report from {@code lead} before the deadline, also when it already passed; changes no payment state. */
    @Transactional
    public boolean warnReceiptAutoConfirmSoon(String paymentRequestId, Instant now, Duration lead) {
        PaymentRequest payment = lockTransferAction(paymentRequestId);
        Instant clock = PaymentTimePolicy.usesBillingTime(payment) ? businessNow() : now, due = payment.getConfirmationDueAt();
        if (!AUTO_CONFIRMABLE_REFUNDS.contains(payment.getType())) remindManualCash(payment, clock, due);
        if (!receiptAutoConfirmable(payment)) return false;
        if (clock.isBefore(due.minus(lead))) return false;
        return notifications.enqueueOnce(payment, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_RECEIPT_AUTO_CONFIRM_SOON,
                payment.getPayeeId(), due.toString());
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DisputeCaseRepository disputeCases;

    private PaymentRequestResponse confirmLocked(PaymentRequest payment, String actorId, String actorRole, String reason) {
        String paymentRequestId = payment.getId();
        PaymentStatus previous = payment.getStatus();
        Instant now = PaymentTimePolicy.usesBillingTime(payment) ? businessNow() : Instant.now();
        payment.setStatus(PaymentStatus.CONFIRMED);
        payment.setPayeeConfirmedAt(now);
        payment.setConfirmedAt(now);
        if (payment.getType() == PaymentType.INITIAL) {
            payment.setContractDueAt(now.plus(Duration.ofHours(contractDueHours)));
        }

        PaymentRequest saved = paymentRequestRepository.save(payment);

        if(saved.getType()==PaymentType.DEPOSIT_ADJUSTMENT) {
            var deposit=depositRecordRepository.findByRentalRequestIdForUpdate(saved.getRentalRequestId()).orElseThrow(()->new IllegalStateException("Deposit record missing"));
            if(deposit.getStatus()!=DepositStatus.HELD)throw new IllegalStateException("Deposit is not held");
            BigDecimal delta=saved.getDirection()==PaymentDirection.TENANT_TO_LANDLORD?saved.getTotalAmount():saved.getTotalAmount().negate();
            BigDecimal held=deposit.getHeldAmount().add(delta);
            if(held.signum()<0)throw new IllegalStateException("Deposit refund exceeds actual held deposit");
            deposit.setHeldAmount(held);deposit.setRefundableAmount(held);depositRecordRepository.save(deposit);
        }

        // Update DepositRecord to HELD (payment row is already locked; deposit last, as above)
        depositRecordRepository.findByInitialPaymentRequestIdForUpdate(saved.getId()).ifPresent(record -> {
            record.setStatus(DepositStatus.HELD);
            record.setHeldAmount(record.getOriginalAmount());
            record.setReceivedConfirmedAt(now);
            depositRecordRepository.save(record);
        });

        depositRecordRepository.findByRefundPaymentRequestIdForUpdate(saved.getId()).ifPresent(record -> {
            record.setStatus(DepositStatus.REFUNDED); record.setHeldAmount(BigDecimal.ZERO); record.setRefundableAmount(BigDecimal.ZERO);
            depositRecordRepository.save(record);
        });

        recordEvent(saved.getId(), PaymentEventType.RECEIPT_CONFIRMED, previous,
                PaymentStatus.CONFIRMED, actorId, actorRole, reason, handoverAudit(saved));

        log.info("[{}] CONFIRMED receipt for PaymentRequest [{}]", actorId, paymentRequestId);
        if(receiptService!=null)receiptService.capture(saved);
        publishOnboardingReceipt(saved);
        if (receiptEvents != null && saved.getType() == PaymentType.INITIAL_PAYMENT_REFUND && saved.getRentalRequestId() != null) {
            // The recipient is always the payee (a system auto-confirmation acts on the tenant's behalf).
            receiptEvents.publishEvent(new com.hs.payment.event.InitialRefundConfirmed(saved.getRentalRequestId(), saved.getPayeeId()));
        }
        // Last, after receipt capture and every same-transaction listener: a failure above rolls the whole confirmation back.
        notifications.enqueue(saved, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_RECEIPT_CONFIRMED, saved.getPayerId());
        return toResponse(saved, actorId);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher receiptEvents;

    private void publishOnboardingReceipt(PaymentRequest payment) {
        if (receiptEvents != null && payment.getRentalRequestId() != null
                && (payment.getType() == PaymentType.INITIAL || payment.getType() == PaymentType.RESERVATION_DEPOSIT)) {
            receiptEvents.publishEvent(new com.hs.payment.event.OnboardingReceiptConfirmed(payment.getRentalRequestId()));
        }
    }

    @Transactional
    public PaymentRequestResponse rejectReceipt(String paymentRequestId, String actorId, RejectReceiptRequest request) {
        return rejectReceipt(paymentRequestId, actorId, request, null);
    }

    @Transactional
    public PaymentRequestResponse rejectReceipt(String paymentRequestId, String actorId, RejectReceiptRequest request,
                                                Instant expectedPayerReportedAt) {
        PaymentRequest payment = lockTransferAction(paymentRequestId);

        if (!actorId.equals(payment.getPayeeId())) {
            throw new AppException(PaymentErrorCode.PAYMENT_REQUEST_FORBIDDEN);
        }

        if (payment.getStatus() != PaymentStatus.TRANSFER_REPORTED) {
            throw new AppException(PaymentErrorCode.INVALID_PAYMENT_STATUS);
        }

        requireCurrentReport(payment, expectedPayerReportedAt);
        if (request.reason() == null || request.reason().isBlank()) {
            throw new AppException(PaymentErrorCode.REJECTION_REASON_REQUIRED);
        }

        Instant now = PaymentTimePolicy.usesBillingTime(payment) ? businessNow() : Instant.now();
        payment.setStatus(PaymentStatus.REJECTED);
        payment.setRejectedAt(now);
        payment.setRejectedReason(request.reason().trim());

        PaymentRequest saved = paymentRequestRepository.save(payment);

        recordEvent(saved.getId(), PaymentEventType.RECEIPT_REJECTED, PaymentStatus.TRANSFER_REPORTED,
                PaymentStatus.REJECTED, actorId, payment.getDirection()==PaymentDirection.LANDLORD_TO_TENANT?"TENANT":"LANDLORD", request.reason().trim(), null);
        if(payment.getType()==PaymentType.DEPOSIT_REFUND) depositRecordRepository.findByRefundPaymentRequestId(saved.getId()).ifPresent(d->{
            d.setStatus(DepositStatus.REFUND_DUE); depositRecordRepository.save(d);
        });

        notifications.enqueue(saved, com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_RECEIPT_REJECTED, saved.getPayerId());
        log.info("Payee [{}] REJECTED receipt for PaymentRequest [{}]: {}", actorId, paymentRequestId, request.reason());
        return toResponse(saved, actorId);
    }

    @Transactional(readOnly = true)
    public PaymentRequestResponse getPaymentRequest(String paymentRequestId, String actorId) {
        PaymentRequest payment = paymentRequestRepository.findById(paymentRequestId)
                .orElseThrow(() -> new AppException(PaymentErrorCode.PAYMENT_REQUEST_NOT_FOUND));

        if (!actorId.equals(payment.getPayerId()) && !actorId.equals(payment.getPayeeId())) {
            throw new AppException(PaymentErrorCode.PAYMENT_REQUEST_FORBIDDEN);
        }

        return toResponse(payment, actorId);
    }

    @Transactional(readOnly = true)
    public Optional<PaymentRequest> findByRentalRequestIdAndType(String rentalRequestId, PaymentType type) {
        return paymentRequestRepository.findByRentalRequestIdAndType(rentalRequestId, type);
    }

    @Transactional(readOnly = true)
    public PaymentRequestResponse getInitialPaymentByRentalRequestId(String rentalRequestId, String actorId) {
        PaymentRequest payment = paymentRequestRepository.findByRentalRequestIdAndType(rentalRequestId, PaymentType.INITIAL)
                .or(() -> paymentRequestRepository.findByRentalRequestIdAndType(rentalRequestId,PaymentType.RESERVATION_DEPOSIT))
                .orElseThrow(() -> new AppException(PaymentErrorCode.PAYMENT_REQUEST_NOT_FOUND));

        if (!actorId.equals(payment.getPayerId()) && !actorId.equals(payment.getPayeeId())) {
            throw new AppException(PaymentErrorCode.PAYMENT_REQUEST_FORBIDDEN);
        }

        return toResponse(payment, actorId);
    }

    @Transactional(readOnly = true)
    public List<PaymentRequestResponse> getMyPaymentRequests(String actorId) {
        List<PaymentRequest> list = paymentRequestRepository.findByPayerIdOrPayeeIdOrderByCreatedAtDesc(actorId, actorId);
        return list.stream().map(p -> toResponse(p, actorId)).toList();
    }

    @Transactional(readOnly = true)
    public List<PaymentEventResponse> getEvents(String paymentRequestId, String actorId) {
        PaymentRequest payment = paymentRequestRepository.findById(paymentRequestId)
                .orElseThrow(() -> new AppException(PaymentErrorCode.PAYMENT_REQUEST_NOT_FOUND));

        if (!actorId.equals(payment.getPayerId()) && !actorId.equals(payment.getPayeeId())) {
            throw new AppException(PaymentErrorCode.PAYMENT_REQUEST_FORBIDDEN);
        }

        return paymentEventRepository.findByPaymentRequestIdOrderByCreatedAtAsc(paymentRequestId).stream()
                .map(e -> PaymentEventResponse.builder()
                        .id(e.getId())
                        .paymentRequestId(e.getPaymentRequestId())
                        .eventType(e.getEventType())
                        .fromStatus(e.getFromStatus())
                        .toStatus(e.getToStatus())
                        .actorId(e.getActorId())
                        .actorRole(e.getActorRole())
                        .reason(e.getReason())
                        .metadataJson(e.getMetadataJson())
                        .createdAt(e.getCreatedAt())
                        .build())
                .toList();
    }

    @Transactional
    public void cancelPaymentByRentalRequest(String rentalRequestId, String reason) {
        java.util.stream.Stream.of(PaymentType.INITIAL,PaymentType.RESERVATION_DEPOSIT)
                .map(t->paymentRequestRepository.findByRentalRequestIdAndType(rentalRequestId,t))
                .flatMap(Optional::stream).forEach(payment -> {
                    if (payment.getStatus() == PaymentStatus.AWAITING_TRANSFER) {
                        requireUnblocked(payment);
                        PaymentStatus oldStatus = payment.getStatus();
                        payment.setStatus(PaymentStatus.CANCELLED);
                        payment.setCancelledAt(businessNow());
                        payment.setCancelledReason(reason);
                        paymentRequestRepository.save(payment);
                        recordEvent(payment.getId(), PaymentEventType.CANCELLED, oldStatus,
                                PaymentStatus.CANCELLED, "SYSTEM", "SYSTEM", reason, null);
                        log.info("PaymentRequest [{}] cancelled due to rental request cancellation: {}",
                                payment.getId(), reason);
                    }
                });
    }

    /** No transfer declaration or positive receipt may be discarded by an immediate cancellation. */
    public static boolean cancellableBeforeTransfer(PaymentRequest p) {
        if(p.getPayerReportedAt()!=null || (p.getPayeeConfirmedAt()!=null || p.getConfirmedAt()!=null)
                && p.getTotalAmount()!=null && p.getTotalAmount().signum()>0)return false;
        return p.getStatus()==PaymentStatus.AWAITING_TRANSFER || p.getStatus()==PaymentStatus.EXPIRED
            || p.getStatus()==PaymentStatus.CANCELLED || p.getStatus()==PaymentStatus.OVERDUE
            || p.getStatus()==PaymentStatus.CONFIRMED && p.getType()==PaymentType.RESERVATION_DEPOSIT
                && p.getTotalAmount()!=null && p.getTotalAmount().signum()==0;
    }

    @Transactional
    public void handleHoldExpired(String rentalRequestId) {
        java.util.stream.Stream.of(PaymentType.INITIAL,PaymentType.RESERVATION_DEPOSIT)
                .map(t->paymentRequestRepository.findByRentalRequestIdAndType(rentalRequestId,t))
                .flatMap(Optional::stream).forEach(payment -> {
                    Instant now = businessNow();
                    if (payment.getStatus() == PaymentStatus.AWAITING_TRANSFER) {
                        requireUnblocked(payment);
                        PaymentStatus oldStatus = payment.getStatus();
                        payment.setStatus(PaymentStatus.EXPIRED);
                        payment.setExpiredAt(now);
                        paymentRequestRepository.save(payment);
                        recordEvent(payment.getId(), PaymentEventType.EXPIRED, oldStatus,
                                PaymentStatus.EXPIRED, "SYSTEM", "SYSTEM", "Hết hạn chuyển khoản giữ chỗ", null);
                        log.info("PaymentRequest [{}] marked EXPIRED because hold expired without payment", payment.getId());
                    }
                });
    }

    @Transactional
    public void createRefundObligation(PaymentRequest initialPayment) {
        createRefundObligation(initialPayment,initialPayment.getTotalAmount(),false);
    }

    /** The caller holds the rental lock. Freeze all confirmed receipts into one transfer obligation. */
    @Transactional
    public void createCancellationRefund(List<PaymentRequest> receipts) {
        if (receipts.isEmpty()) return;
        var sources = receipts.stream().sorted(java.util.Comparator.comparing(PaymentRequest::getId)).map(p -> {
            var locked = paymentRequestRepository.findByIdForUpdate(p.getId()).orElseThrow();
            if (entityManager != null) entityManager.refresh(locked);
            return locked;
        }).toList();
        var first = sources.getFirst();
        if (first.getRentalRequestId() == null || sources.stream().map(PaymentRequest::getId).distinct().count() != sources.size()
                || sources.stream().anyMatch(p -> !isOnboarding(p) || p.getStatus() != PaymentStatus.CONFIRMED
                    || p.getTotalAmount() == null || p.getTotalAmount().signum() <= 0 || !"VND".equals(p.getCurrency())
                    || p.getDirection() != PaymentDirection.TENANT_TO_LANDLORD
                    || !java.util.Objects.equals(first.getRentalRequestId(), p.getRentalRequestId())
                    || !java.util.Objects.equals(first.getListingId(), p.getListingId())
                    || !java.util.Objects.equals(first.getPayerId(), p.getPayerId())
                    || !java.util.Objects.equals(first.getPayeeId(), p.getPayeeId())))
            throw new IllegalStateException("Cancellation refund requires matching confirmed receipts");
        BigDecimal total = sources.stream().map(PaymentRequest::getTotalAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        String key = InitialRefundSources.key(first.getRentalRequestId());
        var existing = paymentRequestRepository.findByOnboardingKey(key);
        if (existing.isPresent()) {
            var refund = existing.get();
            if (refund.getType() != PaymentType.INITIAL_PAYMENT_REFUND || refund.getTotalAmount().compareTo(total) != 0
                    || sources.stream().anyMatch(p -> !InitialRefundSources.covers(refund, p, objectMapper)))
                throw new IllegalStateException("Cancellation refund sources differ; reconciliation required");
            return;
        }
        if (!paymentRequestRepository.findByRentalRequestIdAndTypeIn(first.getRentalRequestId(), List.of(PaymentType.INITIAL_PAYMENT_REFUND)).isEmpty())
            throw new IllegalStateException("A refund already exists; reconciliation required");
        // Prefer the later first-rent receipt's account snapshot when payments were split.
        var accountSource = sources.stream().filter(p -> p.getType() == PaymentType.INITIAL).findFirst().orElse(first);
        var refund = newInitialRefund(accountSource, total, key, InitialRefundSources.freeze(sources, objectMapper));
        int order = 0;
        for (var source : sources.stream().sorted(java.util.Comparator.comparing(p -> p.getType() == PaymentType.INITIAL ? 0 : 1)).toList()) {
            order = saveRefundLineItems(source, refund, false, order);
            linkDepositRefund(source, refund);
        }
        recordEvent(refund.getId(), PaymentEventType.REFUND_OBLIGATION_CREATED, null, PaymentStatus.AWAITING_TRANSFER,
                "SYSTEM", "SYSTEM", "Hai bên đồng ý hủy trước thuê; hoàn gộp toàn bộ khoản thực nhận đã xác nhận, người thuê xác nhận một lần", null);
    }

    /** Refund only confirmed rent when a separately agreed deposit is retained. Never alter the receipt. */
    @Transactional
    public void createRentRefundObligation(PaymentRequest initialPayment,BigDecimal amount) {
        createRefundObligation(initialPayment,amount,true);
    }

    /**
     * Same refund as {@link #createRentRefundObligation}, for the system-finalized default (tenant missed the lease signing
     * deadline): that flow has no other notice to the landlord, who must send this refund, so tell him once.
     */
    @Transactional
    public void createRentRefundObligationNotifyingLandlord(PaymentRequest initialPayment,BigDecimal amount) {
        createRefundObligation(initialPayment,amount,true,null,true);
    }

    /** Bilateral early-exit credit; does not imply a reservation-policy violation. */
    @Transactional public void createAgreedRentRefundObligation(PaymentRequest source,BigDecimal amount){
        createRefundObligation(source,amount,true,"Hoàn tiền thuê thực nhận theo thỏa thuận chấm dứt sớm; không thay đổi cọc hoặc chứng từ gốc");
    }

    private void createRefundObligation(PaymentRequest initialPayment,BigDecimal amount,boolean rentOnly) {
        createRefundObligation(initialPayment,amount,rentOnly,null,false);
    }
    private void createRefundObligation(PaymentRequest initialPayment,BigDecimal amount,boolean rentOnly,String agreedReason) {
        createRefundObligation(initialPayment,amount,rentOnly,agreedReason,false);
    }
    private void createRefundObligation(PaymentRequest initialPayment,BigDecimal amount,boolean rentOnly,String agreedReason,boolean notifyPayer) {
        if(amount==null || amount.signum()<0 || amount.compareTo(initialPayment.getTotalAmount())>0)
            throw new IllegalArgumentException("Invalid refund amount");
        if(amount.signum()==0)return;
        if(initialPayment.getStatus()!=PaymentStatus.CONFIRMED || initialPayment.getTotalAmount().signum()==0)return;
        if(initialPayment.getRentalRequestId()!=null && paymentRequestRepository.findByOnboardingKey(InitialRefundSources.key(initialPayment.getRentalRequestId())).isPresent())
            throw new IllegalStateException("Source receipt is covered by a cancellation refund");
        // Idempotency: check if refund request already created
        Optional<PaymentRequest> existingRefund = paymentRequestRepository.findByOnboardingKey("REFUND:"+initialPayment.getId());
        if (existingRefund.isPresent()) {
            if(existingRefund.get().getTotalAmount().compareTo(amount)!=0)throw new IllegalStateException("Refund obligation amount differs; reconciliation required");
            return;
        }

        PaymentRequest savedRefund = newInitialRefund(initialPayment, amount, "REFUND:"+initialPayment.getId(), null);
        saveRefundLineItems(initialPayment, savedRefund, rentOnly, 0);
        if(!rentOnly) linkDepositRefund(initialPayment, savedRefund);

        recordEvent(savedRefund.getId(), PaymentEventType.REFUND_OBLIGATION_CREATED, null,
                PaymentStatus.AWAITING_TRANSFER, "SYSTEM", "SYSTEM",
                agreedReason!=null?agreedReason:rentOnly?"Hoàn tiền thuê đã nhận; cọc được xử lý riêng theo thông báo vi phạm":"Hai bên đồng ý hủy hồ sơ trước khi ký; chủ nhà cần hoàn khoản thực nhận và người thuê xác nhận nhận đủ", null);
        if(agreedReason!=null||notifyPayer)notifications.enqueue(savedRefund,com.hs.payment.notification.PaymentNotificationWriter.Event.PAYMENT_REQUEST_CREATED,savedRefund.getPayerId());
    }

    private PaymentRequest newInitialRefund(PaymentRequest initialPayment, BigDecimal amount, String key, String sourcesSnapshot) {
        String ref = transferReferenceGenerator.generateUniqueReference();
        BankAccountSnapshotDto tenantAccount = parseSnapshot(initialPayment.getPayerBankAccountSnapshot());

        String qrUrl = "";
        if (tenantAccount != null && tenantAccount.bankBin() != null && tenantAccount.accountNumber() != null) {
            qrUrl = vietQrProvider.generateQrImageUrl(
                    tenantAccount.bankBin(),
                    tenantAccount.accountNumber(),
                    tenantAccount.accountHolderName(),
                    amount,
                    ref
            );
        }

        PaymentRequest refundPayment = PaymentRequest.builder()
                .contractId(initialPayment.getContractId())
                .rentalRequestId(initialPayment.getRentalRequestId())
                .listingId(initialPayment.getListingId())
                .payerId(initialPayment.getPayeeId()) // Landlord must refund
                .payeeId(initialPayment.getPayerId()) // Tenant receives refund
                .type(PaymentType.INITIAL_PAYMENT_REFUND)
                .onboardingKey(key)
                .refundSourcesSnapshot(sourcesSnapshot)
                .direction(PaymentDirection.LANDLORD_TO_TENANT)
                .status(PaymentStatus.AWAITING_TRANSFER)
                .currency("VND")
                .totalAmount(amount)
                .transferReference(ref)
                .payerBankAccountSnapshot(initialPayment.getPayeeBankAccountSnapshot())
                .payeeBankAccountSnapshot(initialPayment.getPayerBankAccountSnapshot())
                .qrProvider("VIETQR_QUICK_LINK")
                .qrImageUrl(qrUrl)
                .dueAt(businessNow().plus(Duration.ofDays(3)))
                .build();

        return paymentRequestRepository.save(refundPayment);
    }

    private void linkDepositRefund(PaymentRequest initialPayment, PaymentRequest savedRefund) {
        depositRecordRepository.findByInitialPaymentRequestId(initialPayment.getId())
                .filter(record -> record.getOriginalAmount() != null && record.getOriginalAmount().signum() > 0).ifPresent(record -> {
            record.setStatus(DepositStatus.REFUND_DUE);
            record.setRefundPaymentRequestId(savedRefund.getId());
            depositRecordRepository.save(record);
        });

    }

    /** Freeze the allocation from the paid receipt, never from an edited listing or current rental quote. */
    private int saveRefundLineItems(PaymentRequest source, PaymentRequest refund, boolean rentOnly, int order) {
        if (rentOnly) {
            saveRefundLine(refund, "RENT_REFUND", "Hoàn tiền thuê", refund.getTotalAmount(), order);
            return order + 1;
        }
        var sourceItems = paymentLineItemRepository.findByPaymentRequestIdOrderBySortOrderAsc(source.getId());
        boolean valid = !sourceItems.isEmpty() && sourceItems.stream().allMatch(item -> item.getAmount() != null && item.getAmount().signum() >= 0);
        BigDecimal sum = valid ? sourceItems.stream().map(com.hs.payment.model.PaymentLineItem::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add) : BigDecimal.ZERO;
        if (valid && sum.compareTo(source.getTotalAmount()) == 0) {
            for (var item : sourceItems) {
                if (item.getAmount().signum() == 0) continue;
                String type = "RENT".equals(item.getType()) ? "RENT_REFUND" : "DEPOSIT".equals(item.getType()) ? "DEPOSIT_REFUND" : "REFUND";
                String name = "RENT".equals(item.getType()) ? "Hoàn tiền thuê kỳ đầu" : "DEPOSIT".equals(item.getType()) ? "Hoàn tiền đặt cọc"
                        : "Hoàn " + (item.getDisplayName() == null || item.getDisplayName().isBlank() ? "khoản đã nhận" : item.getDisplayName());
                saveRefundLine(refund, type, name.substring(0, Math.min(name.length(), 200)), item.getAmount(), order++);
            }
        } else {
            // Legacy receipts may lack allocation rows. Preserve the known total without inventing rent/deposit amounts.
            boolean deposit = source.getType() == PaymentType.RESERVATION_DEPOSIT;
            saveRefundLine(refund, deposit ? "DEPOSIT_REFUND" : "REFUND", deposit ? "Hoàn tiền cọc giữ chỗ" : "Hoàn khoản thanh toán đã nhận", source.getTotalAmount(), order++);
        }
        return order;
    }

    private void saveRefundLine(PaymentRequest refund, String type, String name, BigDecimal amount, int order) {
        paymentLineItemRepository.save(com.hs.payment.model.PaymentLineItem.builder().paymentRequestId(refund.getId())
                .type(type).displayName(name).amount(amount).quantity(1).unitPrice(amount).sortOrder(order).build());
    }

    @Transactional
    public void attachOnboardingToContract(String rentalId,String contractId) {
        for(var p:paymentRequestRepository.findByRentalRequestIdAndTypeIn(rentalId,
                List.of(PaymentType.INITIAL,PaymentType.RESERVATION_DEPOSIT,PaymentType.INITIAL_PAYMENT_REFUND))) {
            if(p.getContractId()!=null && !contractId.equals(p.getContractId()))throw new IllegalStateException("Payment already linked");
            if(p.getContractId()==null){p.setContractId(contractId);paymentRequestRepository.save(p);}
        }
    }

    @Transactional(readOnly = true)
    public boolean isHoldProtected(String rentalRequestId) {
        return java.util.stream.Stream.of(PaymentType.INITIAL,PaymentType.RESERVATION_DEPOSIT)
            .map(t->paymentRequestRepository.findByRentalRequestIdAndType(rentalRequestId,t))
            .flatMap(Optional::stream).anyMatch(p-> switch(p.getStatus()) {
                case CONFIRMED,TRANSFER_REPORTED,REJECTED -> true;
                case AWAITING_TRANSFER -> p.getDueAt()==null || businessNow().isBefore(p.getDueAt()) || blocked(p);
                default -> false;
            });
    }

    @Transactional(readOnly = true)
    public boolean isConfirmed(String rentalRequestId) {
        return java.util.stream.Stream.of(PaymentType.INITIAL,PaymentType.RESERVATION_DEPOSIT)
                .map(t->paymentRequestRepository.findByRentalRequestIdAndType(rentalRequestId,t))
                .flatMap(Optional::stream).anyMatch(p->p.getStatus()==PaymentStatus.CONFIRMED);
    }

    @Transactional(readOnly = true)
    public List<PaymentRequestResponse> getContractPaymentRequests(String contractId, String actorId) {
        return paymentRequestRepository.findForContractAndActor(contractId, actorId).stream()
                .map(payment -> toResponse(payment, actorId)).toList();
    }

    @Transactional
    public void markMonthlyOverdue(String invoiceId, Instant now) {
        paymentRequestRepository.findByInvoiceId(invoiceId).ifPresent(payment -> {
            if (payment.getDueAt() != null && payment.getDueAt().isBefore(now)
                    && payment.getStatus() == PaymentStatus.AWAITING_TRANSFER) {
                payment.setStatus(PaymentStatus.OVERDUE);
                paymentRequestRepository.save(payment);
                recordEvent(payment.getId(), PaymentEventType.OVERDUE,
                        PaymentStatus.AWAITING_TRANSFER, PaymentStatus.OVERDUE,
                        "SYSTEM", "SYSTEM", "Hóa đơn tháng đã quá hạn", null);
            }
        });
    }

    @Transactional(readOnly = true)
    public Optional<PaymentRequest> findByInvoiceId(String invoiceId) {
        return paymentRequestRepository.findByInvoiceId(invoiceId);
    }

    /** Serialize billing decisions against proof submission/receipt confirmation. */
    @Transactional
    public Optional<PaymentRequest> lockMonthlyPayment(String invoiceId) {
        return paymentRequestRepository.findByInvoiceIdForUpdate(invoiceId);
    }

    @Transactional
    public void extendMonthlyDueDate(String invoiceId, Instant newDueAt, String actorId) {
        PaymentRequest payment = lockMonthlyPayment(invoiceId)
                .orElseThrow(() -> new IllegalStateException("Monthly payment missing"));
        if (payment.getType() != PaymentType.MONTHLY_RENT || !List.of(PaymentStatus.AWAITING_TRANSFER,
                PaymentStatus.OVERDUE, PaymentStatus.REJECTED).contains(payment.getStatus()) || blocked(payment)) {
            throw new IllegalStateException("Payment is already reported, disputed or settled");
        }
        Instant previousDue = payment.getDueAt();
        PaymentStatus previousStatus = payment.getStatus();
        payment.setDueAt(newDueAt);
        payment.setStatus(PaymentStatus.AWAITING_TRANSFER);
        paymentRequestRepository.save(payment);
        recordEvent(payment.getId(), PaymentEventType.DUE_DATE_EXTENDED, previousStatus,
                payment.getStatus(), actorId, "LANDLORD", "Dời hạn thanh toán: " + previousDue + " -> " + newDueAt, null);
    }

    public PaymentRequestResponse toResponse(PaymentRequest payment, String actorId) {
        List<PaymentLineItemResponse> lineItems = paymentLineItemRepository
                .findByPaymentRequestIdOrderBySortOrderAsc(payment.getId()).stream()
                .map(item -> PaymentLineItemResponse.builder()
                        .id(item.getId())
                        .type(item.getType())
                        .displayName(item.getDisplayName())
                        .amount(item.getAmount())
                        .quantity(item.getQuantity())
                        .unitPrice(item.getUnitPrice())
                        .calculationDescription(item.getCalculationDescription())
                        .note(item.getNote())
                        .sortOrder(item.getSortOrder())
                        .build())
                .toList();

        List<PaymentEvidenceResponse> evidences = paymentEvidenceRepository
                .findByPaymentRequestIdOrderByCreatedAtDesc(payment.getId()).stream()
                .filter(ev -> currentEvidence(payment, ev))
                .limit(1)
                .map(ev -> PaymentEvidenceResponse.builder()
                        .id(ev.getId())
                        .uploadedBy(ev.getUploadedBy())
                        .storageObjectId(ev.getStorageObjectId())
                        .declaredTransferTime(ev.getDeclaredTransferTime())
                        .bankTransactionReference(ev.getBankTransactionReference())
                        .payerAccountLast4(ev.getPayerAccountLast4())
                        .note(ev.getNote())
                        .createdAt(ev.getCreatedAt())
                        .build())
                .toList();

        boolean paymentBlocked = blocked(payment);
        boolean actionable = !paymentBlocked && actorId != null && (actorId.equals(payment.getPayerId()) || actorId.equals(payment.getPayeeId()))
                && canHandOver(payment);
        boolean cash = payment.getPaymentMethod() == PaymentMethod.CASH && !acceptsReport(payment);
        return PaymentRequestResponse.builder()
                .id(payment.getId())
                .rentalRequestId(payment.getRentalRequestId())
                .contractId(payment.getContractId())
                .invoiceId(payment.getInvoiceId())
                .listingId(payment.getListingId())
                .payerId(payment.getPayerId())
                .payeeId(payment.getPayeeId())
                .type(payment.getType())
                .direction(payment.getDirection())
                .status(payment.getStatus())
                .paymentMethod(payment.getPaymentMethod())
                .paymentBlocked(paymentBlocked)
                .canReportCash(actionable && actorId.equals(payment.getPayerId()))
                .canConfirmDirect(actionable && actorId.equals(payment.getPayeeId()))
                .handedAt(payment.getHandedAt())
                .note(payment.getPaymentNote())
                .currency(payment.getCurrency())
                .totalAmount(payment.getTotalAmount())
                .transferReference(cash ? null : payment.getTransferReference())
                .bankTransactionReference(cash ? null : payment.getBankTransactionReference())
                .payerBankAccountSnapshot(cash ? null : parseSnapshot(payment.getPayerBankAccountSnapshot()))
                .payeeBankAccountSnapshot(cash ? null : parseSnapshot(payment.getPayeeBankAccountSnapshot()))
                .breakdownSnapshot(payment.getBreakdownSnapshot())
                .excludedChargesSnapshot(payment.getExcludedChargesSnapshot())
                .qrProvider(cash ? null : payment.getQrProvider())
                .qrImageUrl(cash ? null : payment.getQrImageUrl())
                .dueAt(payment.getDueAt())
                .payerReportedAt(payment.getPayerReportedAt())
                .payeeConfirmedAt(payment.getPayeeConfirmedAt())
                .confirmedAt(payment.getConfirmedAt())
                .confirmationDueAt(payment.getConfirmationDueAt())
                .contractDueAt(payment.getContractDueAt())
                .rejectedAt(payment.getRejectedAt())
                .rejectedReason(payment.getRejectedReason())
                .cancelledAt(payment.getCancelledAt())
                .cancelledReason(payment.getCancelledReason())
                .expiredAt(payment.getExpiredAt())
                .lineItems(lineItems)
                .evidences(evidences)
                .createdAt(payment.getCreatedAt())
                .updatedAt(payment.getUpdatedAt())
                .build();
    }

    private boolean currentEvidence(PaymentRequest p, PaymentEvidence ev) {
        if (p.getPaymentMethod() == PaymentMethod.CASH)
            return p.getCashProofStorageId() != null && p.getCashProofStorageId().equals(ev.getStorageObjectId());
        if (p.getPayerReportedAt() != null)
            return p.getPayerReportedAt().equals(ev.getDeclaredTransferTime()) && p.getPayerId().equals(ev.getUploadedBy());
        return p.getHandedAt() != null && p.getHandedAt().equals(ev.getDeclaredTransferTime()) && p.getPayeeId().equals(ev.getUploadedBy());
    }

    private void recordEvent(
            String paymentRequestId,
            PaymentEventType eventType,
            PaymentStatus fromStatus,
            PaymentStatus toStatus,
            String actorId,
            String actorRole,
            String reason,
            String metadataJson
    ) {
        PaymentEvent event = PaymentEvent.builder()
                .paymentRequestId(paymentRequestId)
                .eventType(eventType)
                .fromStatus(fromStatus)
                .toStatus(toStatus)
                .actorId(actorId)
                .actorRole(actorRole)
                .reason(reason)
                .metadataJson(metadataJson)
                .createdAt(Instant.now())
                .build();
        paymentEventRepository.save(event);
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            log.error("Failed to serialize object to JSON", e);
            return "{}";
        }
    }

    public BankAccountSnapshotDto parseSnapshot(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, BankAccountSnapshotDto.class);
        } catch (Exception e) {
            log.warn("Failed to parse BankAccountSnapshotDto from JSON: {}", json);
            return null;
        }
    }
}
