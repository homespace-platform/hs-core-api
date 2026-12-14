package com.hs.contract.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hs.common.advice.entity.AppException;
import com.hs.common.time.BillingTime;
import com.hs.contract.advice.ContractErrorCode;
import com.hs.contract.model.constant.ContractStatus;
import com.hs.contract.repository.*;
import com.hs.contract.service.engine.ContractDataBuilder;
import com.hs.listing.model.*;
import com.hs.listing.model.constant.RentalRequestStatus;
import com.hs.listing.notification.RentalRequestNotificationWriter;
import com.hs.listing.notification.RentalRequestNotificationWriter.Event;
import com.hs.listing.notification.RentalRequestNotificationWriter.Side;
import com.hs.listing.repository.*;
import com.hs.listing.service.*;
import com.hs.payment.dto.PaymentRequestResponse;
import com.hs.payment.model.*;
import com.hs.payment.model.constant.*;
import com.hs.payment.repository.PaymentRequestRepository;
import com.hs.payment.repository.DepositRecordRepository;
import com.hs.payment.service.PaymentRequestService;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Coordinates only the pre-tenancy workflow. Confirmed funds never expire into a vacant room. */
@Service @RequiredArgsConstructor @Slf4j
public class RentalOnboardingService {
    @org.springframework.beans.factory.annotation.Autowired private com.hs.payment.service.DepositLedgerService depositLedger;
    @org.springframework.beans.factory.annotation.Autowired private com.hs.payment.repository.DisputeCaseRepository complaintCases;
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;
    @org.springframework.beans.factory.annotation.Autowired
    private AutomaticContractDrafts automaticDrafts;
    @org.springframework.beans.factory.annotation.Autowired
    private com.hs.contract.deposit.DepositAgreementService depositAgreements;
    private final ContractTemplateVersionRepository draftTemplates;
    private final RentalRequestRepository rentals;
    private final RentalStartChangeRepository changes;
    private final RentalOnboardingEventRepository events;
    private final PaymentRequestRepository payments;
    private final PaymentRequestService paymentService;
    private final ContractRepository contracts;
    private final ContractRevisionRepository revisions;
    private final DepositRecordRepository deposits;
    private final SignatureRequestRepository signatures;
    private final ContractDocumentRepository documents;
    private final ParkingReservationService parking;
    private final ListingStatusService listingStatus;
    private final RentalCostCalculator calculator;
    private final ListingRepository listings;
    private final PropertyBranchRepository branches;
    private final BillingTime time;
    private final ObjectMapper mapper;
    private final com.hs.contract.service.engine.ContractDataBuilder builder;
    private final PlatformTransactionManager transactions;
    private final RentalRequestNotificationWriter notifications;
    @Value("${rental.start-change-response-hours:24}") private long responseHours=24;
    @Value("${rental.first-rent-window-hours:24}") private long rentWindowHours=24;
    @Value("${homespace.payment.contract-due-hours:48}") private long signingHours=48;
    @Value("${rental.default-response-hours:24}") private long defaultResponseHours=24;
    @Value("${homespace.signature.mode:INTERNAL}") private String signatureMode="INTERNAL";

    public record StartRequest(@NotNull LocalDate startsOn,@NotBlank @Size(min=10,max=1000) String reason) {}
    public record Decision(boolean approve,@Size(max=1000) String note) {}
    public record View(Instant serverNow,String timezone,String stage,LocalDate startsOn,LocalDate endExclusive,
                       Instant paymentOpensAt,Instant paymentDueAt,Instant signingDueAt,boolean canPrepareContract,
                       boolean canSign,boolean canRequestEarlierStart,long holdMinutes,
                       List<PaymentRequestResponse> payments,List<RentalStartChange> startChanges,String message,String askerRole,
                       Instant cancellationRequestedAt,String cancellationReason,List<RentalOnboardingEvent> history,
                       DefaultView defaultCase,com.hs.payment.dto.DepositLedgerView deposit,boolean canRequestCancellation, String depositAgreementContractId, String depositAgreementStatus,boolean depositAgreementRequired,boolean depositAgreementTenantSigned,
                       LocalDate originalEndExclusive,String leaseTermSource,NextAction nextAction) {}
    /** The single next step of the pre-tenancy flow. Codes are stable identifiers; the clients map them to labels. */
    public record NextAction(String actor,NextActionCode code,Instant dueAt) {}
    /**
     * PAY_DEPOSIT (tenant) · CONFIRM_DEPOSIT (landlord) · REVIEW_PAYMENT (landlord: rejected/overdue proof) ·
     * PREPARE_DEPOSIT_AGREEMENT (system) · SIGN_DEPOSIT_LANDLORD · SIGN_DEPOSIT_TENANT · WAIT_START (nobody, until dueAt) ·
     * PAY_FIRST_RENT (tenant) · FIRST_RENT_OVERDUE (landlord may notify/end) · CONFIRM_FIRST_RENT (landlord) ·
     * PREPARE_LEASE (system) · LEASE_TEMPLATE_REQUIRED (admin) · SIGN_LEASE_LANDLORD · SIGN_LEASE_TENANT ·
     * SIGNING_OVERDUE (landlord reopens or cancels) · RESPOND_DEFAULT_NOTICE (tenant) · DECIDE_CANCELLATION (landlord) ·
     * RESOLUTION_IN_PROGRESS (see the workflow's allowedActions) · SEND_REFUND (landlord) · CONFIRM_REFUND (tenant) · NONE.
     */
    public enum NextActionCode { PAY_DEPOSIT, CONFIRM_DEPOSIT, REVIEW_PAYMENT, PREPARE_DEPOSIT_AGREEMENT, SIGN_DEPOSIT_LANDLORD,
        SIGN_DEPOSIT_TENANT, WAIT_START, PAY_FIRST_RENT, FIRST_RENT_OVERDUE, CONFIRM_FIRST_RENT, PREPARE_LEASE, LEASE_TEMPLATE_REQUIRED,
        SIGN_LEASE_LANDLORD, SIGN_LEASE_TENANT, SIGNING_OVERDUE, RESPOND_DEFAULT_NOTICE, DECIDE_CANCELLATION, RESOLUTION_IN_PROGRESS,
        SEND_REFUND, CONFIRM_REFUND, NONE }
    public record DefaultView(String eligibleKind,Instant notifiedAt,Instant respondBy,String reason,
                              Instant disputedAt,Instant completedAt,boolean canComplete,String policyVersion,boolean automatic) {}
    @Value("${rental.hold-duration-minutes:60}") private long holdMinutes=60;

    private AppException invalid(String message) { return new AppException(ContractErrorCode.CONTRACT_SIGNING_NOT_ALLOWED,message); }
    private RentalRequest rental(String id,String actor) {
        var r=rentals.findByIdForUpdate(id).orElseThrow(()->invalid("Không tìm thấy yêu cầu thuê."));
        if(actor==null || (!actor.equals(r.getOwnerId())&&!actor.equals(r.getRenterId())))throw invalid("Không tìm thấy yêu cầu thuê.");
        return r;
    }
    private PaymentRequest payment(String id,PaymentType type) { return payments.findByRentalRequestIdAndType(id,type).orElse(null); }
    private boolean confirmed(PaymentRequest p) { return p!=null&&p.getStatus()==PaymentStatus.CONFIRMED; }
    private boolean unresolved(PaymentRequest p) { return unresolved(p,time.now()); }
    private static boolean unresolved(PaymentRequest p,Instant now) {
        return p!=null&&p.getStatus()==PaymentStatus.REJECTED
            || p!=null&&p.getStatus()==PaymentStatus.TRANSFER_REPORTED&&p.getConfirmationDueAt()!=null&&!now.isBefore(p.getConfirmationDueAt());
    }
    private boolean depositReady(RentalRequest r) {
        return depositReady(com.hs.contract.deposit.DepositAgreementService.isExempt(r),
            payment(r.getId(),PaymentType.RESERVATION_DEPOSIT),()->payment(r.getId(),PaymentType.INITIAL));
    }
    private boolean depositReady(boolean exempt,PaymentRequest deposit,java.util.function.Supplier<PaymentRequest> initial) {
        if(exempt)return deposit==null||confirmed(deposit);
        return confirmed(deposit)||confirmed(initial.get());
    }
    /** The window a confirmed first rent opens; a landlord-signed lease carries its own. */
    private Instant baseSigningDue(PaymentRequest rent,com.hs.contract.model.Contract lease) {
        if(lease!=null&&lease.getTenantSigningDueAt()!=null)return lease.getTenantSigningDueAt();
        return rent!=null&&rent.getConfirmedAt()!=null?(rent.getContractDueAt()!=null?rent.getContractDueAt():rent.getConfirmedAt().plus(Duration.ofHours(signingHours))):null;
    }
    /** A still-matching, undisputed final signing notice gives the tenant until its response deadline. */
    private Instant withFinalNotice(RentalRequest r,com.hs.contract.model.Contract contract,Instant signDue) {
        return contract!=null&&contract.getStatus()==ContractStatus.TENANT_SIGNATURE_PENDING&&r.getDefaultRespondBy()!=null
                &&"TENANT_SIGNING".equals(r.getDefaultNoticeKind())&&r.getDefaultDisputedAt()==null
                &&(signDue==null||signDue.isBefore(r.getDefaultRespondBy()))
                &&defaultFingerprint(r,"TENANT_SIGNING").equals(r.getDefaultNoticeFingerprint())
                ?r.getDefaultRespondBy():signDue;
    }
    private static boolean signingWindowOpen(boolean listingReserved,boolean paid,boolean depositSigned,Instant clock,Instant opens,Instant due) {
        return listingReserved&&paid&&depositSigned&&!clock.isBefore(opens)&&due!=null&&clock.isBefore(due);
    }
    /** Stored facts of one pre-tenancy flow, already loaded by a batch reader. {@code paused}: a cancellation, an approved refund, a pre-tenancy resolution or a completed default. */
    public record SigningFacts(boolean accepted,boolean paused,boolean listingReserved,LocalDate moveInDate,
                               java.math.BigDecimal depositAmount,PaymentRequest deposit,PaymentRequest rent,
                               com.hs.contract.model.Contract depositDocument,com.hs.contract.model.Contract lease) {}
    /** Read-only twin of the two landlord signing steps of {@link #nextAction}; reads and writes nothing. */
    public Optional<NextAction> landlordSigningStep(SigningFacts f,Instant now) {
        boolean exempt=f.depositAmount()!=null&&f.depositAmount().signum()==0;
        if(!f.accepted()||f.paused()||unresolved(f.deposit(),now)||unresolved(f.rent(),now)
            ||exempt&&f.deposit()!=null&&!confirmed(f.deposit())||!depositReady(exempt,f.deposit(),f::rent))return Optional.empty();
        var document=f.depositDocument();
        if(!exempt&&(document==null||document.getStatus()!=ContractStatus.ACTIVE||document.getSignedAt()==null)) {
            // Same conditions DepositAgreementService.overview allows signing under.
            return document!=null&&document.getStatus()!=ContractStatus.TENANT_SIGNATURE_PENDING&&document.getStatus()!=ContractStatus.CLOSED
                &&f.listingReserved()&&f.depositAmount()!=null&&f.depositAmount().signum()>0
                ?Optional.of(new NextAction("LANDLORD",NextActionCode.SIGN_DEPOSIT_LANDLORD,null)):Optional.empty();
        }
        if(f.lease()==null||f.lease().getStatus()==ContractStatus.TENANT_SIGNATURE_PENDING||f.moveInDate()==null
            ||!confirmed(f.rent())||f.deposit()!=null&&!confirmed(f.deposit()))return Optional.empty();
        var due=baseSigningDue(f.rent(),f.lease());
        return signingWindowOpen(f.listingReserved(),true,true,now,f.moveInDate().atStartOfDay(BillingTime.ZONE).toInstant(),due)
            ?Optional.of(new NextAction("LANDLORD",NextActionCode.SIGN_LEASE_LANDLORD,due)):Optional.empty();
    }
    /** Read-only twin of the DECIDE_CANCELLATION and REVIEW_PAYMENT steps. {@code closing}: completed default, approved refund or resolution. */
    public static Optional<NextAction> landlordDecisionStep(boolean accepted,boolean closing,boolean cancellationRequested,
            PaymentRequest deposit,PaymentRequest rent,Instant now) {
        if(!accepted||closing)return Optional.empty();
        if(cancellationRequested)return Optional.of(new NextAction("LANDLORD",NextActionCode.DECIDE_CANCELLATION,null));
        return unresolved(deposit,now)||unresolved(rent,now)
            ?Optional.of(new NextAction("LANDLORD",NextActionCode.REVIEW_PAYMENT,null)):Optional.empty();
    }
    /** The document whose signing window has to be reopened, and the deadline that passed. */
    public record OverdueSigning(com.hs.contract.model.Contract document,Instant dueAt) {}
    /** Read-only twin of SIGNING_OVERDUE, only where a stored deadline has passed and the reopen action accepts the file. */
    public Optional<OverdueSigning> landlordSigningOverdue(SigningFacts f,Instant now) {
        boolean exempt=f.depositAmount()!=null&&f.depositAmount().signum()==0;
        if(!f.accepted()||f.paused()||unresolved(f.deposit(),now)||unresolved(f.rent(),now)
            ||exempt&&f.deposit()!=null&&!confirmed(f.deposit())||!depositReady(exempt,f.deposit(),f::rent))return Optional.empty();
        var document=f.depositDocument();
        if(!exempt&&(document==null||document.getStatus()!=ContractStatus.ACTIVE||document.getSignedAt()==null)) {
            // DepositAgreementService.reopen also needs the listing still reserved.
            return document!=null&&document.getStatus()==ContractStatus.TENANT_SIGNATURE_PENDING&&f.listingReserved()
                &&passed(document.getTenantSigningDueAt(),now)
                ?Optional.of(new OverdueSigning(document,document.getTenantSigningDueAt())):Optional.empty();
        }
        if(f.lease()==null||!confirmed(f.rent())||f.deposit()!=null&&!confirmed(f.deposit()))return Optional.empty();
        var due=baseSigningDue(f.rent(),f.lease());
        // The rental is only read for a pending lease that would otherwise count as overdue.
        if(f.lease().getStatus()==ContractStatus.TENANT_SIGNATURE_PENDING&&(due==null||passed(due,now))) {
            var r=rentals.findById(f.rent().getRentalRequestId()).orElse(null);
            if(r!=null)due=withFinalNotice(r,f.lease(),due);
        }
        return passed(due,now)?Optional.of(new OverdueSigning(f.lease(),due)):Optional.empty();
    }
    private static boolean passed(Instant due,Instant now) { return due!=null&&!now.isBefore(due); }
    @Transactional public View refresh(String id,String actor) {
        var r=rental(id,actor); sync(r); return view(r,actor);
    }
    /** Read-only twin of {@link #refresh}: same view, no sync side effects and no row lock (for polling and lists). */
    @Transactional(readOnly=true) public View get(String id,String actor) {
        var r=rentals.findById(id).orElseThrow(()->invalid("Không tìm thấy yêu cầu thuê."));
        if(actor==null || (!actor.equals(r.getOwnerId())&&!actor.equals(r.getRenterId())))throw invalid("Không tìm thấy yêu cầu thuê.");
        return view(r,actor);
    }
    private void sync(RentalRequest r) {
        for(var c:changes.findByRentalRequestIdOrderByRequestedAtDesc(r.getId())) {
            if("REQUESTED".equals(c.getStatus())&&(!time.now().isBefore(c.getRespondBy())||c.getRequestedDate().isBefore(time.today()))) {
                c.setStatus("EXPIRED");c.setDecidedAt(time.now());c.setDecidedBy("SYSTEM");changes.save(c);
                notifications.enqueueOthers(r,"SYSTEM",Event.RENTAL_START_CHANGE_EXPIRED);
            }
        }
        if(r.getStatus()!=RentalRequestStatus.ACCEPTED)return;
        if(r.getCancellationRequestedAt()!=null||r.getResolutionWorkflowId()!=null)return;
        var deposit=payment(r.getId(),PaymentType.RESERVATION_DEPOSIT);
        var rent=payment(r.getId(),PaymentType.INITIAL);
        if(depositReady(r)&&(deposit==null||confirmed(deposit))&&rent==null&&!time.today().isBefore(r.getMoveInDate())) {
            var opens=r.getMoveInDate().atStartOfDay(BillingTime.ZONE).toInstant();
            // A delayed restart retains the original opening/deadline; it does not invent a new lease date.
            rent=paymentService.createFirstRent(r,opens,opens.plus(Duration.ofHours(rentWindowHours)));
        }
        final PaymentRequest firstRent=rent;
        if(firstRent!=null) contracts.findByRentalRequestId(r.getId()).ifPresent(contract->{
            paymentService.attachOnboardingToContract(r.getId(),contract.getId());
            if(contract.getStatus()==ContractStatus.DRAFT) {
                contract.setRentalPaymentId(firstRent.getId());
                contract.setPaymentStatus(confirmed(firstRent)?com.hs.contract.model.constant.ContractPaymentStatus.PAID:com.hs.contract.model.constant.ContractPaymentStatus.UNPAID);
                contract.setPaidAt(firstRent.getConfirmedAt());contracts.save(contract);
                var rev=revisions.findById(contract.getCurrentRevisionId()).orElseThrow();
                try { rev.setInitialPaymentSnapshot(mapper.writeValueAsString(builder.onboardingPayment(r,firstRent,Map.of(),List.of()))); revisions.save(rev); }
                catch(java.io.IOException e){throw new IllegalStateException("Không cập nhật được bảng ghi nhận thanh toán.",e);}
            }
        });
    }
    private View view(RentalRequest r,String actor) { return view(r,actor,time.now()); }
    /** @param signingClock instant the signing window is judged at (now, or the verified provider time for a late worker). */
    private View view(RentalRequest r,String actor,Instant signingClock) {
        var deposit=payment(r.getId(),PaymentType.RESERVATION_DEPOSIT);
        var rent=payment(r.getId(),PaymentType.INITIAL);
        var refunds=payments.findByRentalRequestIdAndTypeIn(r.getId(),List.of(PaymentType.INITIAL_PAYMENT_REFUND));
        var opens=r.getMoveInDate().atStartOfDay(BillingTime.ZONE).toInstant();
        var contract=contracts.findByRentalRequestId(r.getId()).orElse(null);
        var signDue=withFinalNotice(r,contract,baseSigningDue(rent,contract));
        boolean depositExempt=com.hs.contract.deposit.DepositAgreementService.isExempt(r);
        boolean depositSigned=depositExempt || depositAgreements==null || depositAgreements.signedOrExempt(r);
        var depositDocument=depositAgreements==null?null:depositAgreements.find(r.getId()).orElse(null);
        if(!depositSigned||r.getCancellationRefundApprovedAt()!=null)signDue=null;
        boolean paid=confirmed(rent)&&(deposit==null||confirmed(deposit));
        boolean signingOpen=r.getStatus()==RentalRequestStatus.ACCEPTED&&r.getCancellationRequestedAt()==null&&r.getResolutionWorkflowId()==null
            &&signingWindowOpen(r.getListing().getOperationalStatus()==com.hs.listing.model.constant.ListingStatus.RESERVED,
                paid,depositSigned,signingClock,opens,signDue);
        String stage,message;
        if(r.getStatus()==RentalRequestStatus.COMPLETED){stage="COMPLETED";message="Đã ký đủ và bắt đầu hợp đồng.";}
        else if(r.getDefaultCompletedAt()!=null){
            stage=r.getStatus().name();
            boolean hasRentRefund=refunds.stream().anyMatch(p->p.getStatus()!=PaymentStatus.CANCELLED
                && p.getDirection()==PaymentDirection.LANDLORD_TO_TENANT && p.getTotalAmount()!=null && p.getTotalAmount().signum()>0);
            message="Người thuê không "+("FIRST_RENT".equals(r.getDefaultNoticeKind())?"thanh toán tháng đầu":"ký hợp đồng thuê")
                +" đúng hạn nên hồ sơ giữ phòng đã bị hủy. Chủ nhà giữ tiền cọc đã nhận. "
                +(hasRentRefund?"Tiền thuê đã nhận được theo dõi trong khoản hoàn riêng.":"Không có tiền thuê cần hoàn.");
        }
        else if(r.getStatus()!=RentalRequestStatus.ACCEPTED){stage=r.getStatus().name();message="Yêu cầu chưa được chấp nhận hoặc không còn hiệu lực.";}
        else if(r.getCancellationRefundApprovedAt()!=null){stage="CANCELLATION_REFUND_PENDING";message="Đã đồng ý hủy. Phòng vẫn được giữ đến khi ghi nhận đủ tiền hoàn. Người thuê có thể xác nhận ngay khi nhận đủ tiền. Nếu có chứng từ hợp lệ và không có tranh chấp liên quan, hệ thống có thể tự xác nhận sau 72 giờ không phản hồi và đã cảnh báo. Tiền mặt không có chứng từ cần người nhận xác nhận.";}
        else if(r.getResolutionWorkflowId()!=null){stage="RESOLUTION_PENDING";message="Đang xử lý hồ sơ trước thuê. Xem đề nghị, phản hồi hoặc khiếu nại tại mục Xử lý cọc và ký bên dưới.";}
        else if(r.getCancellationRequestedAt()!=null){stage="CANCELLATION_REQUESTED";message="Người thuê đề nghị hủy hồ sơ và hoàn tiền; chờ chủ nhà quyết định.";}
        else if(unresolved(deposit)||unresolved(rent)||depositExempt&&deposit!=null&&!confirmed(deposit)){stage="REQUIRES_REVIEW";
            message=deposit!=null&&deposit.getStatus()==PaymentStatus.REJECTED||rent!=null&&rent.getStatus()==PaymentStatus.REJECTED
                ?"Khoản thanh toán đã bị từ chối. Chủ nhà cần mở lại hoặc xác nhận sau khi kiểm tra. Hệ thống không tự xác nhận khoản đã bị từ chối. Phòng tiếp tục được giữ."
                :"Chủ nhà cần kiểm tra và xác nhận hoặc từ chối khoản thanh toán. Phòng tiếp tục được giữ. Tiền mặt không có chứng từ cần người nhận xác nhận. Khoản có chứng từ hợp lệ và không có tranh chấp liên quan có thể được tự xác nhận sau khi cảnh báo và quá hạn phản hồi.";}
        else if(!depositReady(r)&&(deposit!=null&&deposit.getStatus()==PaymentStatus.TRANSFER_REPORTED||rent!=null&&rent.getStatus()==PaymentStatus.TRANSFER_REPORTED)){stage="AWAITING_DEPOSIT_CONFIRMATION";message="Đã báo thanh toán giữ chỗ, chờ chủ nhà xác nhận nhận đủ tiền.";}
        else if(!depositReady(r)){stage="AWAITING_DEPOSIT";message="Chờ thanh toán giữ chỗ trước hạn ghi trên yêu cầu thanh toán.";}
        else if(!depositSigned){stage="AWAITING_DEPOSIT_SIGNATURE";message=depositDocument==null?"Đã xác nhận cọc. Đang chuẩn bị hợp đồng cọc; kiểm tra mẫu và dữ liệu nếu chưa có văn bản. Không chuyển tiền thêm.":"Đã xác nhận tiền. Hai bên cần ký số hợp đồng cọc trước khi ký hợp đồng thuê.";}
        else if(rent==null){stage="WAITING_START";message=depositExempt?"Không yêu cầu đặt cọc, bỏ qua hợp đồng cọc. Tiền thuê tháng đầu và ký hợp đồng thuê mở vào ngày bắt đầu thuê.":"Đã xác nhận cọc. Tiền tháng đầu và ký hợp đồng mở vào ngày bắt đầu thuê.";}
        else if(!paid){
            boolean reported=rent.getStatus()==PaymentStatus.TRANSFER_REPORTED;
            stage=reported?"AWAITING_RENT_CONFIRMATION":rent.getDueAt()!=null&&!time.now().isBefore(rent.getDueAt())?"REQUIRES_REVIEW":"AWAITING_FIRST_RENT";
            message=reported?"Chờ chủ nhà xác nhận tiền tháng đầu.":depositExempt?(stage.equals("REQUIRES_REVIEW")?"Đã quá hạn thanh toán tiền thuê tháng đầu; hồ sơ không yêu cầu đặt cọc. Hệ thống gửi thông báo cuối với hạn 24 giờ, sau đó tự hủy giữ phòng nếu chưa thanh toán (không có tiền cọc để giữ lại).":"Chờ tiền thuê tháng đầu; hồ sơ không yêu cầu đặt cọc và không cần ký hợp đồng cọc. Nếu quá hạn, hệ thống gửi thông báo cuối rồi tự hủy giữ phòng."):"Chờ tiền thuê tháng đầu; không thu lại tiền cọc. Quá hạn cần hai bên đối soát, không tự đổi ngày thuê.";
        } else if(contract==null){
            var templateProblem=ContractDraftTemplates.problem(draftTemplates,r.getListing().getCategory());
            stage=templateProblem==null?"PREPARING_CONTRACT":"CONTRACT_TEMPLATE_REQUIRED";
            message=templateProblem==null
                ?(depositExempt?"Đã xác nhận tiền thuê tháng đầu. Không yêu cầu hợp đồng cọc. Bản nháp hợp đồng thuê chưa được tạo; hệ thống sẽ tự thử lại. Nếu chờ lâu, vui lòng liên hệ hỗ trợ; không chuyển tiền lần nữa.":"Đã xác nhận đủ cọc và tiền tháng đầu. Bản nháp chưa được tạo; hệ thống sẽ tự thử lại. Nếu chờ lâu, vui lòng liên hệ hỗ trợ; không chuyển tiền lần nữa.")
                :ContractDraftTemplates.message(templateProblem);
        }
        else {stage=signingOpen?"READY_TO_SIGN":"REQUIRES_REVIEW";message=signingOpen?"Đã xác nhận đủ tiền. Mở bản nháp để kiểm tra, hoàn thiện văn bản và ký trước hạn.":"Đã quá hạn hoàn tất ký; cần hai bên xử lý hồ sơ, không tự giải phóng phòng hoặc ghi lùi ngày ký.";}
        var rows=new ArrayList<PaymentRequestResponse>();
        for(var p:Arrays.asList(deposit,rent))if(p!=null)rows.add(paymentService.getPaymentRequest(p.getId(),actor));
        for(var refund:refunds)rows.add(paymentService.getPaymentRequest(refund.getId(),actor));
        boolean earlier=r.getStatus()==RentalRequestStatus.ACCEPTED&&r.getResolutionWorkflowId()==null&&r.getCancellationRequestedAt()==null&&depositReady(r)&&rent==null
            &&r.getMoveInDate().isAfter(time.today())&&(contract==null||contract.getStatus()==ContractStatus.DRAFT)
            &&changes.findByRentalRequestIdOrderByRequestedAtDesc(r.getId()).stream().noneMatch(c->"REQUESTED".equals(c.getStatus()));
        var originalEnd=r.getMoveInDate().plusMonths(r.getLeaseMonths());
        var end=originalEnd;
        String termSource=null;
        if(contract!=null && contract.getSignedAt()!=null) {
            end=ContractLeaseCalc.end(contract,r);
            if(!end.equals(originalEnd))termSource=contract.getAgreedEarlyEndExclusive()!=null?"EARLY_EXIT":"SIGNED_ADJUSTMENT";
        }
        return new View(time.now(),BillingTime.ZONE.toString(),stage,r.getMoveInDate(),end,
            opens,rent!=null?rent.getDueAt():null,signDue,r.getStatus()==RentalRequestStatus.ACCEPTED&&r.getResolutionWorkflowId()==null&&r.getCancellationRequestedAt()==null&&paid&&(contract==null||contract.getStatus()==ContractStatus.DRAFT),signingOpen&&contract!=null,earlier,holdMinutes,
            rows,changes.findByRentalRequestIdOrderByRequestedAtDesc(r.getId()),message,actor.equals(r.getOwnerId())?"LANDLORD":"TENANT",r.getCancellationRequestedAt(),r.getCancellationReason(),events.findByRentalRequestIdOrderByOccurredAtDesc(r.getId()),
            defaultView(r),depositLedger.forRental(r.getId()),canCancel(r,contract),depositDocument==null?null:depositDocument.getId(),depositDocument==null?null:depositDocument.getStatus().name(),!depositExempt,
            depositAgreements!=null && depositAgreements.tenantHasSigned(r.getId()),originalEnd,termSource,
            nextAction(stage,r,deposit,rent,refunds,depositDocument,contract,opens,signDue));
    }
    /** Past the window the tenant cannot sign any more (DepositAgreementService.validateSigning); only the landlord can reopen. */
    NextAction tenantDepositSigning(com.hs.contract.model.Contract deposit) {
        var due=deposit.getTenantSigningDueAt();
        return due!=null&&!time.now().isBefore(due) ? new NextAction("LANDLORD",NextActionCode.SIGNING_OVERDUE,due)
            : new NextAction("TENANT",NextActionCode.SIGN_DEPOSIT_TENANT,due);
    }
    /** Derived from the same facts as the stage above, so the two can never disagree. */
    private NextAction nextAction(String stage,RentalRequest r,PaymentRequest deposit,PaymentRequest rent,List<PaymentRequest> refunds,
                                  com.hs.contract.model.Contract depositDocument,com.hs.contract.model.Contract lease,Instant opens,Instant signDue) {
        var def=r.getDefaultNoticeAt()!=null&&r.getDefaultCompletedAt()==null&&r.getDefaultDisputedAt()==null&&r.getDefaultRespondBy()!=null
            &&time.now().isBefore(r.getDefaultRespondBy());
        // The notice only counts while the tenant still owes what it named; once they paid or signed the next step is the landlord's.
        // (defaultKind() is null inside the response window by design, so the stage - same facts - tells whether it is still owed.)
        boolean owed="FIRST_RENT".equals(r.getDefaultNoticeKind())?"AWAITING_FIRST_RENT".equals(stage)
            :"TENANT_SIGNING".equals(r.getDefaultNoticeKind())&&"READY_TO_SIGN".equals(stage);
        if(def && owed && r.getStatus()==RentalRequestStatus.ACCEPTED)return new NextAction("TENANT",NextActionCode.RESPOND_DEFAULT_NOTICE,r.getDefaultRespondBy());
        return switch(stage) {
            case "AWAITING_DEPOSIT" -> new NextAction("TENANT",NextActionCode.PAY_DEPOSIT,deposit!=null?deposit.getDueAt():rent!=null?rent.getDueAt():null);
            case "AWAITING_DEPOSIT_CONFIRMATION" -> new NextAction("LANDLORD",NextActionCode.CONFIRM_DEPOSIT,
                deposit!=null&&deposit.getStatus()==PaymentStatus.TRANSFER_REPORTED?deposit.getConfirmationDueAt():rent!=null?rent.getConfirmationDueAt():null);
            case "AWAITING_DEPOSIT_SIGNATURE" -> depositDocument==null ? new NextAction("SYSTEM",NextActionCode.PREPARE_DEPOSIT_AGREEMENT,null)
                : depositDocument.getStatus()==ContractStatus.TENANT_SIGNATURE_PENDING ? tenantDepositSigning(depositDocument)
                : new NextAction("LANDLORD",NextActionCode.SIGN_DEPOSIT_LANDLORD,null);
            case "WAITING_START" -> new NextAction("NONE",NextActionCode.WAIT_START,opens);
            case "AWAITING_FIRST_RENT" -> new NextAction("TENANT",NextActionCode.PAY_FIRST_RENT,rent!=null?rent.getDueAt():null);
            case "AWAITING_RENT_CONFIRMATION" -> new NextAction("LANDLORD",NextActionCode.CONFIRM_FIRST_RENT,rent!=null?rent.getConfirmationDueAt():null);
            case "PREPARING_CONTRACT" -> new NextAction("SYSTEM",NextActionCode.PREPARE_LEASE,null);
            case "CONTRACT_TEMPLATE_REQUIRED" -> new NextAction("SYSTEM",NextActionCode.LEASE_TEMPLATE_REQUIRED,null);
            case "READY_TO_SIGN" -> lease!=null&&lease.getStatus()==ContractStatus.TENANT_SIGNATURE_PENDING
                ? new NextAction("TENANT",NextActionCode.SIGN_LEASE_TENANT,signDue) : new NextAction("LANDLORD",NextActionCode.SIGN_LEASE_LANDLORD,signDue);
            case "REQUIRES_REVIEW" -> unresolved(deposit)||unresolved(rent) ? new NextAction("LANDLORD",NextActionCode.REVIEW_PAYMENT,null)
                : rent!=null&&!confirmed(rent) ? new NextAction("LANDLORD",NextActionCode.FIRST_RENT_OVERDUE,null)
                : new NextAction("LANDLORD",NextActionCode.SIGNING_OVERDUE,null);
            case "CANCELLATION_REQUESTED" -> new NextAction("LANDLORD",NextActionCode.DECIDE_CANCELLATION,null);
            case "RESOLUTION_PENDING" -> new NextAction("NONE",NextActionCode.RESOLUTION_IN_PROGRESS,null);
            case "CANCELLATION_REFUND_PENDING" -> refunds.stream().anyMatch(p->p.getStatus()==PaymentStatus.TRANSFER_REPORTED)
                ? new NextAction("TENANT",NextActionCode.CONFIRM_REFUND,null) : new NextAction("LANDLORD",NextActionCode.SEND_REFUND,null);
            default -> new NextAction("NONE",NextActionCode.NONE,null);
        };
    }
    @Transactional public View requestEarlier(String id,String actor,StartRequest request) {
        var r=rental(id,actor);sync(r);
        if(!actor.equals(r.getRenterId())||!view(r,actor).canRequestEarlierStart())throw invalid("Hồ sơ không cho phép đề nghị bắt đầu sớm.");
        validateDate(r,request.startsOn());
        changes.save(RentalStartChange.builder().rentalRequestId(id).previousDate(r.getMoveInDate()).requestedDate(request.startsOn())
            .reason(request.reason().trim()).status("REQUESTED").requestedAt(time.now())
            .respondBy(min(time.now().plus(Duration.ofHours(responseHours)),request.startsOn().plusDays(1).atStartOfDay(BillingTime.ZONE).toInstant())).build());
        notifications.enqueue(r,Event.RENTAL_START_CHANGE_REQUESTED,Side.OWNER);
        return view(r,actor);
    }
    private void validateDate(RentalRequest r,LocalDate date) {
        if(date==null||date.isBefore(time.today())||!date.isBefore(r.getMoveInDate()))throw invalid("Ngày mới phải từ hôm nay và trước ngày bắt đầu hiện tại.");
        if(r.getListing().getAvailableFrom()!=null&&date.isBefore(r.getListing().getAvailableFrom()))throw invalid("Tài sản chưa sẵn sàng bàn giao vào ngày này.");
    }
    @Transactional public View decideEarlier(String id,String changeId,String actor,Decision decision) {
        var r=rental(id,actor);sync(r);
        var change=changes.findById(changeId).filter(c->id.equals(c.getRentalRequestId())).orElseThrow(()->invalid("Không tìm thấy đề nghị."));
        if(r.getResolutionWorkflowId()!=null)throw invalid("Đang xử lý hồ sơ trước thuê; chưa thể đổi ngày bắt đầu.");
        if(!actor.equals(r.getOwnerId())||!"REQUESTED".equals(change.getStatus())||r.getStatus()!=RentalRequestStatus.ACCEPTED)throw invalid("Đề nghị không còn chờ chủ nhà quyết định.");
        if(decision.approve()) {
            if(r.getCancellationRequestedAt()!=null)throw invalid("Đang chờ quyết định hủy hồ sơ; chưa thể đổi ngày bắt đầu thuê.");
            validateDate(r,change.getRequestedDate());
            if(!change.getPreviousDate().equals(r.getMoveInDate())||!depositReady(r)||payment(id,PaymentType.INITIAL)!=null)throw invalid("Điều kiện thuê hoặc thanh toán đã thay đổi; vui lòng tạo đề nghị mới.");
            var contract=contracts.findByRentalRequestId(id).orElse(null);
            if(contract!=null) {
                contract=contracts.findByIdForUpdate(contract.getId()).orElseThrow();
                if(contract.getStatus()!=ContractStatus.DRAFT)throw invalid("Đã bắt đầu ký, không thể sửa ngày thuê trực tiếp.");
            }
            var listing=r.getListing();
            if(listing.getOperationalStatus()!=com.hs.listing.model.constant.ListingStatus.RESERVED)throw invalid("Tài sản không còn ở trạng thái giữ chỗ.");
            if(listing.getBranchId()!=null)branches.findByIdForUpdate(listing.getBranchId()).orElseThrow();
            else listings.findByIdForUpdate(listing.getId()).orElseThrow();
            parking.releaseReservationsForRequest(id);
            // The old hold is released only inside this transaction; any failed capacity check rolls everything back.
            calculator.calculate(listing,change.getRequestedDate(),r.getLeaseMonths(),r.getOccupantCount(),r.getMotorbikeCount(),r.getCarCount(),r.getDepositAmount());
            r.setMoveInDate(change.getRequestedDate());rentals.save(r);
            parking.createHeldReservations(r,listing,null);
            if(contract!=null) {
                var rev=revisions.findById(contract.getCurrentRevisionId()).orElseThrow();
                try {
                    Map<String,Object> lease=mapper.readValue(rev.getLeaseSnapshot(),new TypeReference<>(){});
                    lease.putAll(ContractDataBuilder.leaseTerms(r));
                    var next=new com.hs.contract.model.ContractRevision();
                    org.springframework.beans.BeanUtils.copyProperties(rev,next,"id","revisionNumber","createdAt","updatedAt");
                    next.setRevisionNumber(revisions.findMaxRevisionNumberByContractId(contract.getId())+1);
                    next.setLeaseSnapshot(mapper.writeValueAsString(lease));next.setRevisionNote("Hai bên đồng ý bắt đầu thuê sớm: "+change.getId());
                    next=revisions.saveAndFlush(next);contract.setCurrentRevisionId(next.getId());contracts.save(contract);
                }catch(java.io.IOException e){throw new IllegalStateException("Không đọc được điều khoản thuê.",e);}
            }
        }
        change.setStatus(decision.approve()?"APPROVED":"REJECTED");change.setDecidedAt(time.now());change.setDecidedBy(actor);change.setResponseNote(decision.note());changes.save(change);
        notifications.enqueue(r,decision.approve()?Event.RENTAL_START_CHANGE_APPROVED:Event.RENTAL_START_CHANGE_REJECTED,Side.RENTER);
        sync(r);return view(r,actor);
    }
    @Transactional public View withdrawEarlier(String id,String changeId,String actor) {
        var r=rental(id,actor);sync(r);
        var c=changes.findById(changeId).filter(x->id.equals(x.getRentalRequestId())).orElseThrow(()->invalid("Không tìm thấy đề nghị."));
        if(!actor.equals(r.getRenterId())||!"REQUESTED".equals(c.getStatus()))throw invalid("Không thể rút đề nghị này.");
        c.setStatus("WITHDRAWN");c.setDecidedAt(time.now());c.setDecidedBy(actor);changes.save(c);
        notifications.enqueue(r,Event.RENTAL_START_CHANGE_WITHDRAWN,Side.OWNER);return view(r,actor);
    }
    @Transactional public void validateSigning(String rentalId,String actor) { validateSigning(rentalId,actor,time.now()); }
    /**
     * Commit-time check for an already provider-signed request: the deadline is judged at the verified signing time
     * (never later than now), so a worker running seconds after the deadline cannot void an in-time signature.
     */
    @Transactional public void validateSigning(String rentalId,String actor,Instant signedAt) {
        var r=rental(rentalId,actor);sync(r);
        Instant now=time.now(),at=signedAt==null||signedAt.isAfter(now)?now:signedAt;
        if(!view(r,actor,at).canSign())throw invalid("Chưa đến ngày bắt đầu thuê, chưa xác nhận đủ tiền hoặc đã hết hạn ký. Vui lòng xem tiến trình nhận nhà.");
    }
    public record Cancellation(@NotBlank @Size(min=10,max=1000) String reason) {}
    /** Either party can release an unpaid hold without waiting for its timeout. */
    @Transactional public View cancelUnpaid(String id,String actor) {
        var r=rental(id,actor);
        boolean owner=actor.equals(r.getOwnerId());
        var target=owner?RentalRequestStatus.CANCELLED_BY_OWNER:RentalRequestStatus.CANCELLED_BY_RENTER;
        if(r.getStatus()==RentalRequestStatus.ACCEPTED && r.getCancellationRefundApprovedAt()!=null)
            throw invalid("Chờ người thuê xác nhận nhận đủ tiền hoàn trước khi hủy hồ sơ.");
        if(Set.of(RentalRequestStatus.CANCELLED_BY_RENTER,RentalRequestStatus.CANCELLED_BY_OWNER).contains(r.getStatus()))return view(r,actor);
        if(!Set.of(RentalRequestStatus.PENDING,RentalRequestStatus.ACCEPTED).contains(r.getStatus()))throw invalid("Yêu cầu không còn ở bước có thể hủy giữ chỗ.");
        var c=contracts.findByRentalRequestId(id).orElse(null);
        if(c!=null) {
            c=contracts.findByIdForUpdate(c.getId()).orElseThrow();
            if(c.getStatus()!=ContractStatus.DRAFT || c.getSignedAt()!=null || signatureNeedsReconciliation(c))throw invalid("Đã bắt đầu ký hoặc cần đối soát; không thể hủy giữ chỗ ngay.");
        }
        var rows=new ArrayList<PaymentRequest>();
        for(var type:List.of(PaymentType.RESERVATION_DEPOSIT,PaymentType.INITIAL)) {
            var p=payments.findByRentalRequestIdAndTypeForUpdate(id,type).orElse(null);
            if(p!=null) {
                if(paymentService.blocked(p))throw invalid("Cần xử lý khiếu nại thanh toán trước khi hủy giữ chỗ.");
                if(!PaymentRequestService.cancellableBeforeTransfer(p))throw invalid("Đã có tiền/chứng từ cần đối soát. Hãy dùng đề nghị hủy và hoàn tiền, không hủy giữ chỗ ngay.");
                rows.add(p);
            }
        }
        var d=deposits.findByRentalRequestIdForUpdate(id).orElse(null);
        if(d!=null && (d.getHeldAmount()!=null&&d.getHeldAmount().signum()>0 || d.getRetainedAmount()!=null&&d.getRetainedAmount().signum()>0))throw invalid("Đã nhận cọc; cần xử lý theo quy trình hủy và hoàn tiền.");
        String reason=owner?"Chủ nhà hủy yêu cầu thuê trước khi chuyển tiền":"Người thuê hủy yêu cầu thuê trước khi chuyển tiền";
        for(var p:rows)if(p.getStatus()!=PaymentStatus.CONFIRMED && p.getStatus()!=PaymentStatus.CANCELLED) {
            p.setStatus(PaymentStatus.CANCELLED);p.setCancelledAt(time.now());p.setCancelledReason(reason);payments.save(p);
        }
        if(c!=null){c.setStatus(ContractStatus.CANCELLED);contracts.save(c);}
        boolean held=r.getStatus()==RentalRequestStatus.ACCEPTED;
        r.setStatus(target);r.setHoldExpiresAt(null);r.setCancellationReason(reason);rentals.save(r);
        for(var change:changes.findByRentalRequestIdOrderByRequestedAtDesc(id))if("REQUESTED".equals(change.getStatus())) {
            change.setStatus("WITHDRAWN");change.setDecidedAt(time.now());change.setDecidedBy(actor);changes.save(change);
        }
        parking.releaseReservationsForRequest(id);
        if(held)listingStatus.releaseReserved(r.getListing(),actor,reason);
        audit(r,actor,owner?"OWNER_CANCELLED_UNPAID":"TENANT_CANCELLED_UNPAID",reason);
        notifications.enqueueOthers(r,actor,Event.RENTAL_REQUEST_CANCELLED);
        return view(r,actor);
    }
    private void requireUnsigned(RentalRequest r) {
        var contract=contracts.findByRentalRequestId(r.getId()).orElse(null);
        if(contract!=null)contract=contracts.findByIdForUpdate(contract.getId()).orElseThrow();
        if(!canCancel(r,contract))throw invalid(PreTenancyCancellation.fullySigned(contract)?PreTenancyCancellation.LEASE_SIGNED
            :"Không thể hủy lúc này: chữ ký đang xử lý hoặc hồ sơ đang có đề nghị khác.");
    }
    /** Lease fully signed or a signature in flight blocks; a fully signed deposit agreement only forfeits the deposit. */
    private boolean canCancel(RentalRequest r,com.hs.contract.model.Contract c) {
        if(r.getResolutionWorkflowId()!=null||r.getCancellationRefundApprovedAt()!=null||r.getStatus()!=RentalRequestStatus.ACCEPTED)return false;
        var dc=depositAgreements==null?null:depositAgreements.find(r.getId()).orElse(null);
        return !PreTenancyCancellation.fullySigned(c)&&!signatureInProgress(c)&&!signatureInProgress(dc);
    }
    private boolean signatureInProgress(com.hs.contract.model.Contract c) {
        return c!=null&&PreTenancyCancellation.signatureInProgress(signatures.findByContractIdOrderByCreatedAtDesc(c.getId()));
    }
    /** Used by cancelUnpaid only: any completed tenant signature or in-flight request needs reconciliation. */
    private boolean signatureNeedsReconciliation(com.hs.contract.model.Contract c) {
        var rows=signatures.findByContractIdOrderByCreatedAtDesc(c.getId());
        return PreTenancyCancellation.signatureInProgress(rows)||rows.stream().anyMatch(x->x.getStatus()==com.hs.contract.model.constant.SignatureRequestStatus.SIGNED&&x.getSignerRole()==com.hs.contract.model.constant.SignerRole.TENANT);
    }
    @Transactional public View requestCancellation(String id,String actor,Cancellation p) {
        var r=rental(id,actor);requireUnsigned(r);
        if(!actor.equals(r.getRenterId())||r.getCancellationRequestedAt()!=null)throw invalid("Không thể gửi đề nghị này.");
        r.setCancellationRequestedAt(time.now());r.setCancellationReason(p.reason().trim());rentals.save(r);
        audit(r,actor,"CANCELLATION_REQUESTED",p.reason().trim());
        notifications.enqueue(r,Event.RENTAL_CANCELLATION_REQUESTED,Side.OWNER);return view(r,actor);
    }
    @Transactional public View decideCancellation(String id,String actor,Decision p) {
        var r=rental(id,actor);requireUnsigned(r);
        if(!actor.equals(r.getOwnerId())||r.getCancellationRequestedAt()==null)throw invalid("Không có đề nghị hủy chờ chủ nhà quyết định.");
        if(p.approve()) {
            var dc=depositAgreements==null?null:depositAgreements.find(id).map(d->contracts.findByIdForUpdate(d.getId()).orElseThrow()).orElse(null);
            var held=deposits.findByRentalRequestIdForUpdate(id).orElse(null);
            boolean forfeit=PreTenancyCancellation.forfeits(dc,held);
            var receipts=new java.util.ArrayList<com.hs.payment.model.PaymentRequest>();
            for(var type:List.of(PaymentType.RESERVATION_DEPOSIT,PaymentType.INITIAL)) {
                var payment=payments.findByRentalRequestIdAndTypeForUpdate(id,type).orElse(null);
                if(payment==null)continue;
                if(payment.getStatus()==PaymentStatus.TRANSFER_REPORTED)
                    throw invalid("Hãy xác nhận hoặc từ chối khoản thanh toán trước khi quyết định hủy.");
                if(confirmed(payment)){
                    if(payment.getTotalAmount().signum()>0)receipts.add(payment);
                }
                else {payment.setStatus(PaymentStatus.CANCELLED);payment.setCancelledAt(time.now());payment.setCancelledReason("Hai bên đồng ý hủy hồ sơ nhận nhà");payments.save(payment);}
            }
            boolean refundRequired=PreTenancyCancellation.refund(paymentService,receipts,held,forfeit,time.now());
            if(forfeit)deposits.save(held);
            r.setHoldExpiresAt(null);
            if(refundRequired)r.setCancellationRefundApprovedAt(time.now());
            else {
                r.setStatus(RentalRequestStatus.CANCELLED_BY_RENTER);
                contracts.findByRentalRequestId(id).ifPresent(c->{c.setStatus(ContractStatus.CANCELLED);contracts.save(c);});
                if(PreTenancyCancellation.endDepositAgreement(depositAgreements,dc,held,id))contracts.save(dc);
                parking.releaseReservationsForRequest(id);listingStatus.releaseReserved(r.getListing(),actor,"Hai bên đồng ý hủy hồ sơ chưa phát sinh khoản hoàn");
            }
            rentals.save(r);
        }else {r.setCancellationRequestedAt(null);r.setCancellationReason(null);rentals.save(r);}
        audit(r,actor,p.approve()?"CANCELLATION_APPROVED":"CANCELLATION_REJECTED",p.note());
        // Refund still owed: the request stays ACCEPTED and is not cancelled until the tenant confirms every receipt.
        notifications.enqueue(r,!p.approve()?Event.RENTAL_CANCELLATION_REJECTED
            :r.getStatus()==RentalRequestStatus.ACCEPTED?Event.RENTAL_CANCELLATION_REFUND_PENDING:Event.RENTAL_REQUEST_CANCELLED,Side.RENTER);
        return view(r,actor);
    }
    public record ReviewDecision(boolean received,@NotBlank @Size(min=10,max=1000) String reason, PaymentMethod paymentMethod) {}
    @Transactional public View reopenSigning(String id,String actor,Cancellation note) {
        var r=rental(id,actor);var rent=payments.findByRentalRequestIdAndTypeForUpdate(id,PaymentType.INITIAL).orElseThrow(()->invalid("Chưa có khoản tiền tháng đầu."));
        if(!actor.equals(r.getOwnerId())||r.getStatus()!=RentalRequestStatus.ACCEPTED||!confirmed(rent)||!depositReady(r)||r.getCancellationRequestedAt()!=null||r.getCancellationRefundApprovedAt()!=null)
            throw invalid("Chỉ chủ nhà được mở lại ký sau khi đã đối soát đủ tiền.");
        rent.setContractDueAt(time.now().plus(Duration.ofHours(signingHours)));payments.save(rent);
        contracts.findByRentalRequestId(id).ifPresent(c->{
            if(c.getTenantSigningDueAt()!=null){c.setTenantSigningDueAt(rent.getContractDueAt());contracts.save(c);}
        });
        audit(r,actor,"SIGNING_REOPENED",note.reason());
        notifications.enqueue(r,Event.RENTAL_SIGNING_WINDOW_REOPENED,Side.RENTER);return view(r,actor);
    }
    @Transactional public View resolveReview(String id,String paymentId,String actor,ReviewDecision decision) {
        var r=rental(id,actor);
        entityManager.refresh(r);
        if(!actor.equals(r.getOwnerId())||r.getStatus()!=RentalRequestStatus.ACCEPTED)throw invalid("Không có quyền xử lý đối soát.");
        var p=payments.findById(paymentId).filter(x->id.equals(x.getRentalRequestId())).orElseThrow(()->invalid("Không tìm thấy khoản thanh toán."));
        entityManager.refresh(p,jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if(!PaymentRequestService.isOnboarding(p)||!(p.getStatus()==PaymentStatus.REJECTED
                ||p.getStatus()==PaymentStatus.AWAITING_TRANSFER&&p.getDueAt()!=null&&!time.now().isBefore(p.getDueAt())))throw invalid("Khoản thanh toán không ở trạng thái cần kiểm tra.");
        if(paymentService.blocked(p)) throw invalid("Khoản tiền đang được giải quyết khiếu nại.");
        if(decision.received() && decision.paymentMethod()==null)
            throw invalid("Vui lòng chọn phương thức thực nhận trước khi xác nhận.");
        audit(r,actor,decision.received()?"PAYMENT_RECEIPT_VERIFIED":"PAYMENT_REOPENED",decision.reason());
        if(decision.received()) paymentService.confirmLateReceipt(p,actor,decision.paymentMethod());
        else {
            var previousHold=r.getHoldExpiresAt();
            p.setStatus(PaymentStatus.AWAITING_TRANSFER);p.setRejectedReason(decision.reason().trim());p.setDueAt(time.now().plus(Duration.ofHours(rentWindowHours)));payments.save(p);r.setHoldExpiresAt(p.getDueAt());rentals.save(r);
            if(!Objects.equals(previousHold,r.getHoldExpiresAt()))notifications.enqueue(r,Event.RENTAL_HOLD_EXTENDED,Side.RENTER);
        }
        sync(r);return view(r,actor);
    }
    private Instant min(Instant a,Instant b){return a.isBefore(b)?a:b;}

    /** Called in the verified landlord-signature transaction. Never use the machine clock for this window. */
    public void landlordSigned(com.hs.contract.model.Contract contract) {
        contract.setTenantSigningDueAt(time.now().plus(Duration.ofHours(signingHours)));
    }

    private String defaultKind(RentalRequest r) {
        if(complaintCases!=null && complaintCases.existsByRentalRequestIdAndActiveKeyIsNotNull(r.getId()))return null;
        if(rentals.findByListingIdAndStatus(r.getListing().getId(),RentalRequestStatus.ACCEPTED).stream().anyMatch(other->!other.getId().equals(r.getId())))return null;
        if(r.getResolutionWorkflowId()!=null)return null;
        if(depositAgreements!=null && !depositAgreements.signedOrExempt(r))return null;
        // A tenant response pauses only the completion of the current notice (see defaultView); it must not disable defaults forever.
        if(r.getStatus()!=RentalRequestStatus.ACCEPTED || r.getCancellationRequestedAt()!=null
                || !Set.of("RESERVATION_DEFAULT_V1","RESERVATION_DEFAULT_V2","RESERVATION_DEFAULT_V3").contains(Objects.toString(r.getReservationPolicyVersion(),"")) || r.getReservationPolicyAcceptedAt()==null
                || r.getListing().getOperationalStatus()!=com.hs.listing.model.constant.ListingStatus.RESERVED)return null;
        var d=deposits.findByRentalRequestId(r.getId()).orElse(null);
        if(d==null || d.getStatus()!=DepositStatus.HELD || d.getHeldAmount()==null || d.getHeldAmount().signum()<=0)return null;
        var c=contracts.findByRentalRequestId(r.getId()).orElse(null);
        if(c!=null && (c.getSignedAt()!=null || c.getParentContractId()!=null || c.getCurrentRevisionId()==null
                || !Set.of(ContractStatus.DRAFT,ContractStatus.TENANT_SIGNATURE_PENDING).contains(c.getStatus())))return null;
        // A signed/unknown provider transaction must be reconciled, never classified as a tenant no-show.
        for(var s:c==null?List.<com.hs.contract.model.SignatureRequest>of():signatures.findByContractIdOrderByCreatedAtDesc(c.getId())) {
            if(s.getProviderSignatureValue()!=null && s.getStatus()!=com.hs.contract.model.constant.SignatureRequestStatus.SIGNED)return null;
            if(s.getStatus()==com.hs.contract.model.constant.SignatureRequestStatus.SIGNED
                    && s.getSignerRole()==com.hs.contract.model.constant.SignerRole.TENANT)return null;
            if(!Set.of(com.hs.contract.model.constant.SignatureRequestStatus.SIGNED,
                    com.hs.contract.model.constant.SignatureRequestStatus.REJECTED,
                    com.hs.contract.model.constant.SignatureRequestStatus.CANCELLED,
                    com.hs.contract.model.constant.SignatureRequestStatus.EXPIRED).contains(s.getStatus()))return null;
        }
        var deposit=payment(r.getId(),PaymentType.RESERVATION_DEPOSIT);
        var rent=payment(r.getId(),PaymentType.INITIAL);
        if(!depositReady(r) || rent==null || deposit!=null&&!confirmed(deposit)
                || Set.of(PaymentStatus.TRANSFER_REPORTED,PaymentStatus.REJECTED).contains(rent.getStatus()))return null;
        // An unpaid first month deliberately has no contract yet. The reservation agreement,
        // confirmed deposit, final notice and response window govern this branch instead.
        if(c==null && Set.of(PaymentStatus.AWAITING_TRANSFER,PaymentStatus.OVERDUE,PaymentStatus.EXPIRED).contains(rent.getStatus())
                && rent.getDueAt()!=null&&!time.now().isBefore(rent.getDueAt()))return "FIRST_RENT";
        if(c==null)return null;
        var revision=revisions.findById(c.getCurrentRevisionId()).orElse(null);
        if(revision==null)return null;
        var renderIdentity=ContractPreviewIdentity.fingerprint(revision,signatureMode);
        boolean documentReady=documents.findByContractIdAndRevisionId(c.getId(),c.getCurrentRevisionId()).stream()
            .anyMatch(doc->doc.getStatus()==com.hs.contract.model.constant.DocumentGenerationStatus.READY
                && doc.getDocumentType()==com.hs.contract.model.constant.ContractDocumentType.PDF
                && doc.getStorageObjectId()!=null && (doc.getPurpose()==com.hs.contract.model.constant.DocumentPurpose.SIGNED_LANDLORD
                    || renderIdentity.equals(doc.getRenderFingerprint())));
        if(!documentReady)return null; // The landlord must have prepared a complete reviewable contract.
        if(c.getStatus()==ContractStatus.DRAFT && Set.of(PaymentStatus.AWAITING_TRANSFER,PaymentStatus.OVERDUE,PaymentStatus.EXPIRED).contains(rent.getStatus())
                && rent.getDueAt()!=null&&!time.now().isBefore(rent.getDueAt()))return "FIRST_RENT";
        if(c.getStatus()==ContractStatus.TENANT_SIGNATURE_PENDING && confirmed(rent) && c.getTenantSigningDueAt()!=null
                && !time.now().isBefore(c.getTenantSigningDueAt())
                && signatures.findByContractIdOrderByCreatedAtDesc(c.getId()).stream().anyMatch(s->s.getStatus()==com.hs.contract.model.constant.SignatureRequestStatus.SIGNED
                    && s.getSignerRole()==com.hs.contract.model.constant.SignerRole.LANDLORD && c.getCurrentRevisionId().equals(s.getRevisionId())))return "TENANT_SIGNING";
        return null;
    }
    private String defaultFingerprint(RentalRequest r,String kind) {
        var p=payment(r.getId(),PaymentType.INITIAL);
        if("FIRST_RENT".equals(kind)) {
            var d=deposits.findByRentalRequestId(r.getId()).orElseThrow();
            var legacy=contracts.findByRentalRequestId(r.getId()).orElse(null);
            var legacyIdentity=legacy==null?"NO_CONTRACT":legacy.getCurrentRevisionId()+":"+ContractPreviewIdentity.fingerprint(revisions.findById(legacy.getCurrentRevisionId()).orElseThrow(),signatureMode);
            return kind+":"+r.getId()+":"+r.getMoveInDate()+":"+r.getLeaseMonths()+":"+r.getReservationPolicyVersion()
                +":"+d.getInitialPaymentRequestId()+":"+d.getHeldAmount().stripTrailingZeros().toPlainString()+":"+p.getId()+":"+p.getTotalAmount().stripTrailingZeros().toPlainString()+":"+p.getDueAt()+":"+p.getStatus()+":"+legacyIdentity;
        }
        var c=contracts.findByRentalRequestId(r.getId()).orElseThrow();
        var revision=revisions.findById(c.getCurrentRevisionId()).orElseThrow();
        return kind+":"+c.getCurrentRevisionId()+":"+ContractPreviewIdentity.fingerprint(revision,signatureMode)+":"+c.getTenantSigningDueAt()+":"+p.getId()+":"+p.getDueAt()+":"+p.getContractDueAt()+":"+p.getStatus();
    }
    private DefaultView defaultView(RentalRequest r) {
        var kind=defaultKind(r);
        boolean complete=kind!=null && r.getDefaultDisputedAt()==null && kind.equals(r.getDefaultNoticeKind()) && r.getDefaultRespondBy()!=null
            && !time.now().isBefore(r.getDefaultRespondBy()) && defaultFingerprint(r,kind).equals(r.getDefaultNoticeFingerprint());
        return new DefaultView(kind,r.getDefaultNoticeAt(),r.getDefaultRespondBy(),r.getDefaultNoticeReason(),r.getDefaultDisputedAt(),r.getDefaultCompletedAt(),complete,r.getReservationPolicyVersion(),
            depositAgreements!=null && !com.hs.contract.deposit.DepositAgreementService.isExempt(r) && depositAgreements.signedOrExempt(r));
    }
    private void owner(RentalRequest r,String actor) { if(!actor.equals(r.getOwnerId()))throw invalid("Chỉ chủ nhà được thực hiện."); }
    @Transactional public View notifyDefault(String id,String actor,Cancellation note) {
        var r=rental(id,actor);owner(r,actor);sync(r);
        issueDefaultNotice(r,actor,note.reason().trim());return view(r,actor);
    }
    private void issueDefaultNotice(RentalRequest r,String actor,String reason) {
        String id=r.getId();
        contracts.findByRentalRequestId(id).ifPresent(c->contracts.findByIdForUpdate(c.getId()).orElseThrow());
        var kind=defaultKind(r);if(kind==null)throw invalid("Chưa đủ điều kiện: cần cọc thực nhận, thỏa thuận giữ cọc và quá hạn do người thuê; quá hạn ký cần văn bản chủ nhà đã ký. Không được có khoản/chữ ký đang đối soát.");
        if(defaultView(r).canComplete())return;
        var fingerprint=defaultFingerprint(r,kind);
        // Same facts: the system never re-sends; only the landlord may re-issue after the tenant responded to this notice.
        boolean landlordReissueAfterResponse=r.getDefaultDisputedAt()!=null && actor.equals(r.getOwnerId());
        if(fingerprint.equals(r.getDefaultNoticeFingerprint()) && !landlordReissueAfterResponse)return;
        // A landlord re-issue opens a new response window (the old response stays in the audit log); a SYSTEM re-notice after a
        // fact change must not erase the tenant's pending response.
        if(landlordReissueAfterResponse)r.setDefaultDisputedAt(null);
        r.setDefaultNoticeKind(kind);r.setDefaultNoticeAt(time.now());
        r.setDefaultRespondBy(time.now().plus(Duration.ofHours(Math.max(24,defaultResponseHours))));
        r.setDefaultNoticeReason(reason);
        // The final response window is actionable: the tenant can still pay/sign, not merely wait to lose the deposit.
        if("FIRST_RENT".equals(kind)) {
            var rent=payments.findByRentalRequestIdAndTypeForUpdate(id,PaymentType.INITIAL).orElseThrow();
            rent.setStatus(PaymentStatus.AWAITING_TRANSFER);rent.setDueAt(r.getDefaultRespondBy());payments.save(rent);
        } else {
            var c=contracts.findByRentalRequestId(id).orElseThrow();
            c.setTenantSigningDueAt(r.getDefaultRespondBy());contracts.save(c);
        }
        r.setDefaultNoticeFingerprint(defaultFingerprint(r,kind));rentals.save(r);
        audit(r,actor,"DEFAULT_NOTICE",kind+"; hạn phản hồi "+r.getDefaultRespondBy()+"; "+reason);
        notifications.enqueueOthers(r,actor,Event.RENTAL_DEFAULT_NOTICE_ISSUED);
    }
    @Transactional public View disputeDefault(String id,String actor,Cancellation note) {
        var r=rental(id,actor);
        if(!actor.equals(r.getRenterId()) || r.getDefaultNoticeAt()==null || r.getStatus()!=RentalRequestStatus.ACCEPTED)throw invalid("Không có thông báo đang xử lý.");
        // Already disputed for this notice: repeat returns the current view without a new audit or notification.
        if(r.getDefaultDisputedAt()!=null&&!r.getDefaultDisputedAt().isBefore(r.getDefaultNoticeAt()))return view(r,actor);
        r.setDefaultDisputedAt(time.now());rentals.save(r);audit(r,actor,"DEFAULT_DISPUTED",note.reason());
        notifications.enqueue(r,Event.RENTAL_DEFAULT_DISPUTED,Side.OWNER);return view(r,actor);
    }
    public record DefaultCompletion(@NotBlank @Size(min=10,max=500) String reason,
                                    @AssertTrue boolean tenantNotified,@AssertTrue boolean vacantPossessionConfirmed) {}
    @Transactional public View completeDefault(String id,String actor,DefaultCompletion note) {
        var r=rental(id,actor);owner(r,actor);
        if(r.getDefaultCompletedAt()!=null)return view(r,actor); // Retry must not release another tenant's new hold.
        finalizeDefault(r,actor,note);return view(r,actor);
    }
    private void finalizeDefault(RentalRequest r,String actor,DefaultCompletion note) {
        String id=r.getId();
        var c=contracts.findByRentalRequestId(id).map(existing->contracts.findByIdForUpdate(existing.getId()).orElseThrow()).orElse(null);
        if(!note.tenantNotified() || !note.vacantPossessionConfirmed() || !defaultView(r).canComplete())throw invalid("Chưa đủ hạn, điều kiện đã thay đổi hoặc còn vấn đề cần đối soát.");
        var listing=listings.findByIdForUpdate(r.getListing().getId()).orElseThrow(()->invalid("Không tìm thấy lượt giữ phòng."));
        if(entityManager!=null)entityManager.refresh(listing);
        if(listing.getOperationalStatus()!=com.hs.listing.model.constant.ListingStatus.RESERVED
            || rentals.findByListingIdAndStatus(listing.getId(),RentalRequestStatus.ACCEPTED).stream().anyMatch(other->!other.getId().equals(id)))
            throw invalid("Lượt giữ phòng đã thay đổi; cần đối soát trước khi xử lý cọc.");
        var rent=payments.findByRentalRequestIdAndTypeForUpdate(id,PaymentType.INITIAL).orElseThrow();
        var deposit=deposits.findByRentalRequestIdForUpdate(id).orElseThrow();
        if(confirmed(rent)) {
            var refundable=rent.getTotalAmount().subtract(rent.getId().equals(deposit.getInitialPaymentRequestId())?deposit.getHeldAmount():java.math.BigDecimal.ZERO);
            if(refundable.signum()<0)throw invalid("Sổ cọc không khớp khoản đã nhận, cần đối soát.");
            paymentService.createRentRefundObligationNotifyingLandlord(rent,refundable);
        } else {rent.setStatus(PaymentStatus.CANCELLED);rent.setCancelledAt(time.now());rent.setCancelledReason(note.reason());payments.save(rent);}
        PreTenancyCancellation.retain(deposit,time.now(),note.reason());deposits.save(deposit);
        if(c!=null){c.setStatus(ContractStatus.CANCELLED);contracts.save(c);}
        r.setStatus(RentalRequestStatus.CANCELLED_BY_SYSTEM);r.setDefaultCompletedAt(time.now());r.setHoldExpiresAt(null);rentals.save(r);
        for(var change:changes.findByRentalRequestIdOrderByRequestedAtDesc(id))if("REQUESTED".equals(change.getStatus())) {
            change.setStatus("EXPIRED");change.setDecidedAt(time.now());change.setDecidedBy(actor);changes.save(change);
        }
        parking.releaseReservationsForRequest(id);listingStatus.releaseReserved(listing,actor,"Đã hủy giữ phòng do người thuê quá hạn; chủ nhà giữ tiền cọc đã nhận");
        if(depositAgreements!=null && !com.hs.contract.deposit.DepositAgreementService.isExempt(r) && depositAgreements.signedOrExempt(r))
            depositAgreements.terminateForTenantDefault(id,"Lỗi Bên B (người thuê): "+r.getDefaultNoticeKind()+"; "+note.reason());
        audit(r,actor,"DEFAULT_COMPLETED","Lỗi Bên B (người thuê): "+r.getDefaultNoticeKind()+"; giữ cọc "+deposit.getRetainedAmount()+"; "+note.reason());
        notifications.enqueueOthers(r,actor,Event.RENTAL_REQUEST_CANCELLED_BY_SYSTEM);
    }
    /** Called under a rental lock by the scheduler. Never infer tenant fault from an unsigned/unready agreement. */
    @Transactional public void processDue(String id) {
        var r=rentals.findByIdForUpdate(id).orElseThrow();
        if(entityManager!=null)entityManager.refresh(r);
        sync(r);
        if(depositAgreements!=null && com.hs.contract.deposit.DepositAgreementService.isExempt(r)) { expireUnpaidWithoutDeposit(r); return; }
        if(depositAgreements==null || !depositAgreements.signedOrExempt(r) || r.getDefaultCompletedAt()!=null)return;
        var dc=depositAgreements.find(id).orElse(null);
        if(dc==null || dc.getSignedAt()==null || dc.getStatus()!=ContractStatus.ACTIVE)return;
        contracts.findByIdForUpdate(dc.getId()).orElseThrow();
        contracts.findByRentalRequestId(id).ifPresent(c->contracts.findByIdForUpdate(c.getId()).orElseThrow());
        for(var type:List.of(PaymentType.RESERVATION_DEPOSIT,PaymentType.INITIAL))
            payments.findByRentalRequestIdAndTypeForUpdate(id,type).ifPresent(p->{if(entityManager!=null)entityManager.refresh(p);});
        var kind=defaultKind(r);if(kind==null)return;
        if(defaultView(r).canComplete()) {
            finalizeDefault(r,"SYSTEM",new DefaultCompletion("Người thuê không hoàn tất "+("FIRST_RENT".equals(kind)?"thanh toán tháng đầu":"ký hợp đồng thuê")+" sau hạn cuối; hệ thống tự động chấm dứt HĐ cọc do lỗi bên thuê.",true,true));
        } else issueDefaultNotice(r,"SYSTEM","Người thuê chưa "+("FIRST_RENT".equals(kind)?"thanh toán tháng đầu":"ký hợp đồng thuê")+" đúng hạn. Cần hoàn tất trước hạn cuối ghi bên dưới. Nếu vẫn chưa hoàn tất khi hết hạn, hệ thống sẽ hủy giữ phòng và chủ nhà giữ tiền cọc. Nếu có khiếu nại hoặc khoản tiền, chữ ký cần kiểm tra, hệ thống sẽ tạm dừng xử lý.");
    }
    static final String NO_DEPOSIT_RENT_NOTICE="NO_DEPOSIT_FIRST_RENT_NOTICE";
    private static final Set<PaymentStatus> UNPAID_RENT=Set.of(PaymentStatus.AWAITING_TRANSFER,PaymentStatus.OVERDUE,PaymentStatus.EXPIRED); // REJECTED: only the landlord can reopen
    /**
     * A zero-deposit hold has no default flow (nothing to forfeit), so an unpaid first month used to keep the room
     * reserved forever. The tenant gets one final 24h window, then the hold ends with nothing retained.
     * Paused while a complaint, a cancellation or an in-flight signature exists; a fully signed lease is never touched.
     */
    private void expireUnpaidWithoutDeposit(RentalRequest r) {
        if(r.getStatus()!=RentalRequestStatus.ACCEPTED || r.getCancellationRequestedAt()!=null
            || r.getCancellationRefundApprovedAt()!=null || r.getResolutionWorkflowId()!=null)return;
        if(complaintCases!=null && complaintCases.existsByRentalRequestIdAndActiveKeyIsNotNull(r.getId()))return;
        // Unlocked read first: this runs every tick for every zero-deposit rental, so lock only one that is really overdue.
        if(!overdueUnpaidRent(payment(r.getId(),PaymentType.INITIAL)))return;
        // Lock order as processDue/issueDefaultNotice: contract, then payments (deposit before first rent).
        var c=contracts.findByRentalRequestId(r.getId()).map(x->contracts.findByIdForUpdate(x.getId()).orElseThrow()).orElse(null);
        lockedPayment(r.getId(),PaymentType.RESERVATION_DEPOSIT);
        var rent=lockedPayment(r.getId(),PaymentType.INITIAL);
        if(!overdueUnpaidRent(rent))return;
        if(c!=null && (PreTenancyCancellation.fullySigned(c) || PreTenancyCancellation.signatureInProgress(signatures.findByContractIdOrderByCreatedAtDesc(c.getId()))))return;
        // Newest of notice/reopen wins: a landlord who reopened the deadline after the notice gets a fresh final notice.
        boolean noticed=false;
        for(var e:events.findByRentalRequestIdOrderByOccurredAtDesc(r.getId())) {
            if(NO_DEPOSIT_RENT_NOTICE.equals(e.getAction())){noticed=true;break;}
            if("PAYMENT_REOPENED".equals(e.getAction()))break;
        }
        if(!noticed) {
            var finalDue=time.now().plus(Duration.ofHours(Math.max(24,defaultResponseHours)));
            rent.setStatus(PaymentStatus.AWAITING_TRANSFER);rent.setDueAt(finalDue);payments.save(rent);
            audit(r,"SYSTEM",NO_DEPOSIT_RENT_NOTICE,"Quá hạn thanh toán tháng đầu; hạn cuối "+finalDue+", sau đó tự hủy giữ phòng.");
            notifications.enqueueOthers(r,"SYSTEM",Event.RENTAL_HOLD_EXTENDED);
            return;
        }
        String reason="Người thuê không thanh toán tháng đầu sau hạn cuối; hệ thống tự hủy giữ phòng (không có cọc để giữ lại).";
        for(var type:List.of(PaymentType.RESERVATION_DEPOSIT,PaymentType.INITIAL))
            payments.findByRentalRequestIdAndTypeForUpdate(r.getId(),type).filter(p->p.getStatus()!=PaymentStatus.CONFIRMED&&p.getStatus()!=PaymentStatus.CANCELLED)
                .ifPresent(p->{p.setStatus(PaymentStatus.CANCELLED);p.setCancelledAt(time.now());p.setCancelledReason(reason);payments.save(p);});
        if(c!=null){c.setStatus(ContractStatus.CANCELLED);contracts.save(c);}
        r.setStatus(RentalRequestStatus.CANCELLED_BY_SYSTEM);r.setHoldExpiresAt(null);r.setCancellationReason(reason);rentals.save(r);
        for(var change:changes.findByRentalRequestIdOrderByRequestedAtDesc(r.getId()))if("REQUESTED".equals(change.getStatus())) {
            change.setStatus("EXPIRED");change.setDecidedAt(time.now());change.setDecidedBy("SYSTEM");changes.save(change);
        }
        parking.releaseReservationsForRequest(r.getId());listingStatus.releaseReserved(r.getListing(),"SYSTEM",reason);
        audit(r,"SYSTEM","NO_DEPOSIT_HOLD_CANCELLED",reason);
        notifications.enqueueOthers(r,"SYSTEM",Event.RENTAL_REQUEST_CANCELLED_BY_SYSTEM);
    }
    private boolean overdueUnpaidRent(PaymentRequest rent) {
        return rent!=null && rent.getDueAt()!=null && !time.now().isBefore(rent.getDueAt()) && UNPAID_RENT.contains(rent.getStatus());
    }
    private PaymentRequest lockedPayment(String rentalId,PaymentType type) {
        var p=payments.findByRentalRequestIdAndTypeForUpdate(rentalId,type).orElse(null);
        if(p!=null&&entityManager!=null)entityManager.refresh(p); // the unlocked read may have cached an older state
        return p;
    }
    private void audit(RentalRequest r,String actor,String action,String note) {
        events.save(RentalOnboardingEvent.builder().rentalRequestId(r.getId()).actorId(actor).action(action).note(note).occurredAt(time.now()).build());
    }
    @Scheduled(fixedDelayString="${rental.expiration-check-delay-ms:30000}") public void tick() {
        String after=""; List<RentalRequest> batch;
        do {
            batch=rentals.findNextOnboardingBatch(RentalRequestStatus.ACCEPTED,after,PageRequest.of(0,100));
            if(!batch.isEmpty())after=batch.getLast().getId();
            for(var r:batch)try{
                new TransactionTemplate(transactions).executeWithoutResult(tx->processDue(r.getId()));
                // A separate transaction: draft/template errors cannot roll back newly opened rent.
                if(automaticDrafts!=null)automaticDrafts.tryCreate(r.getId());
            }
            catch(Exception e){log.error("RENTAL_ONBOARDING_SYNC_FAILED rental={}",r.getId(),e);}
        }while(batch.size()==100);
    }
}
