package com.hs.contract.deposit;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hs.common.advice.entity.AppException;
import com.hs.common.context.CurrentUser;
import com.hs.common.payment.ReservationPolicy;
import com.hs.common.time.BillingTime;
import com.hs.contract.advice.ContractErrorCode;
import com.hs.contract.model.*;
import com.hs.contract.model.constant.*;
import com.hs.contract.repository.*;
import com.hs.contract.service.engine.*;
import com.hs.listing.model.*;
import com.hs.listing.model.constant.*;
import com.hs.listing.repository.RentalRequestRepository;
import com.hs.payment.model.*;
import com.hs.payment.model.constant.*;
import com.hs.payment.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Separate deposit domain; reuses the existing versioned PDF/SmartCA envelope, never lease activation. */
@Service @RequiredArgsConstructor
public class DepositAgreementService {
    private final DepositAgreementRepository agreements;
    private final ContractRepository contracts;
    private final SignatureRequestRepository signatures;
    private final ContractRevisionRepository revisions;
    private final ContractTemplateVersionRepository templates;
    private final RentalRequestRepository rentals;
    private final com.hs.listing.repository.RentalOnboardingEventRepository events;
    private final DepositRecordRepository ledgers;
    private final PaymentRequestRepository payments;
    private final PaymentLineItemRepository lines;
    private final ContractDataBuilder builder;
    private final ContractFieldCatalog catalog;
    private final com.hs.contract.service.ContractPartyKycGuard partyKyc;
    private final ObjectMapper mapper;
    private final BillingTime time;
    private final com.hs.contract.notification.AgreementSigningNotificationWriter signingNotices;
    @Value("${rental.deposit-signing-hours:48}") private long signingHours=48;
    @Value("${homespace.payment.contract-due-hours:48}") private long leaseSigningHours=48;
    private static final TypeReference<Map<String,Object>> MAP=new TypeReference<>(){};
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter STAMP=DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").withZone(BillingTime.ZONE);
    public static boolean isDeposit(Contract c){return c!=null && DepositFieldCatalog.KIND.equals(c.getAgreementKind());}
    /** Use the accepted rental amount, never a later edit to the live listing or a missing amount. */
    public static boolean isExempt(RentalRequest r){return r.getDepositAmount()!=null && r.getDepositAmount().signum()==0;}
    private AppException invalid(String text){return new AppException(ContractErrorCode.CONTRACT_SIGNING_NOT_ALLOWED,text);}

    @Transactional(readOnly=true)
    public RentalRequest participant(String rentalId,String actor) {
        var r=rentals.findById(rentalId).orElseThrow(()->invalid("Không tìm thấy yêu cầu thuê."));
        if(actor==null||!actor.equals(r.getOwnerId())&&!actor.equals(r.getRenterId()))throw invalid("Không có quyền đọc hồ sơ cọc.");
        return r;
    }
    @Transactional(readOnly=true)
    public Optional<Contract> find(String rentalId) {
        return agreements.findByRentalRequestId(rentalId).flatMap(d->contracts.findById(d.getSigningContractId()));
    }

    /** A verified tenant signature is binding even before the final PDF/status has been committed. */
    @Transactional(readOnly=true)
    public boolean tenantHasSigned(String rentalId) {
        return find(rentalId).filter(c -> c.getSignedAt()!=null || c.getStatus()==ContractStatus.ACTIVE
            || signatures.findByContractIdOrderByCreatedAtDesc(c.getId()).stream().anyMatch(s ->
                s.getSignerRole()==SignerRole.TENANT && s.getStatus()==SignatureRequestStatus.SIGNED)).isPresent();
    }

    /** End the obligation; preserve both signatures, the frozen terms and the signed PDF. */
    @Transactional
    public void terminateForTenantDefault(String rentalId,String reason) {
        terminateSigned(rentalId,reason,"DEPOSIT_TERMINATED_TENANT_DEFAULT");
    }

    /** A completed pre-tenancy cancellation ends a fully signed deposit agreement (forfeited or refunded deposit alike). */
    @Transactional
    public void terminateForCancellation(String rentalId,String reason) {
        terminateSigned(rentalId,reason,"DEPOSIT_TERMINATED_CANCELLATION");
    }

    private void terminateSigned(String rentalId,String reason,String action) {
        var found=find(rentalId).orElseThrow(()->invalid("Thiếu hợp đồng cọc đã ký."));
        var c=contracts.findByIdForUpdate(found.getId()).orElseThrow();
        if(c.getStatus()==ContractStatus.TERMINATED)return;
        if(c.getStatus()!=ContractStatus.ACTIVE || c.getSignedAt()==null)throw invalid("Hợp đồng cọc chưa ký đủ; không tự xử lý mất cọc.");
        c.setStatus(ContractStatus.TERMINATED);c.setTerminationCompletedAt(time.now());contracts.save(c);
        audit(rentalId,"SYSTEM",action,reason);
    }

    /**
     * A root lease that ended TERMINATED (unilateral or overdue termination) must not leave its fully signed
     * deposit agreement looking active. Lifecycle metadata only; signed PDF and signatures are untouched.
     */
    @Transactional
    public void terminateWithLease(Contract lease,String reason) {
        if(lease==null || lease.getParentContractId()!=null || isDeposit(lease) || lease.getStatus()!=ContractStatus.TERMINATED)return;
        var found=find(lease.getRentalRequestId());
        if(found.isEmpty())return;
        var c=contracts.findByIdForUpdate(found.get().getId()).orElseThrow();
        if(!Objects.equals(lease.getLandlordId(),c.getLandlordId()) || !Objects.equals(lease.getTenantId(),c.getTenantId()))return;
        if(c.getStatus()!=ContractStatus.ACTIVE || c.getSignedAt()==null)return;
        c.setStatus(ContractStatus.TERMINATED);c.setTerminationCompletedAt(time.now());contracts.save(c);
        audit(lease.getRentalRequestId(),"SYSTEM","DEPOSIT_TERMINATED_WITH_LEASE",reason);
    }

    /** Called with the lease locked; completion changes lifecycle metadata only. */
    @Transactional
    public void completeAfterLeaseSettlement(Contract lease,ContractClosure settlement) {
        if(lease.getParentContractId()!=null || isDeposit(lease) || lease.getStatus()!=ContractStatus.CLOSED || lease.getSignedAt()==null
            || !lease.getId().equals(settlement.getContractId()) || !"CLOSED".equals(settlement.getStatus()) || settlement.getClosedAt()==null)
            throw invalid("Chưa hoàn tất quyết toán hợp đồng thuê để đóng hợp đồng cọc.");
        var found=find(lease.getRentalRequestId());
        if(found.isEmpty())return;
        var c=contracts.findByIdForUpdate(found.get().getId()).orElseThrow();
        if(!isDeposit(c) || c.getParentContractId()!=null || !Objects.equals(lease.getRentalRequestId(),c.getRentalRequestId())
            || !Objects.equals(lease.getLandlordId(),c.getLandlordId()) || !Objects.equals(lease.getTenantId(),c.getTenantId()))
            throw invalid("Hợp đồng cọc không khớp các bên của hợp đồng thuê.");
        if(c.getStatus()!=ContractStatus.ACTIVE || c.getSignedAt()==null)return;
        c.setStatus(ContractStatus.CLOSED);contracts.save(c);
        audit(lease.getRentalRequestId(),"SYSTEM","DEPOSIT_CLOSED_LEASE_SETTLEMENT",
            "Hoàn tất HĐ cọc theo quyết toán HĐ thuê "+lease.getContractNumber()+" tại "+STAMP.format(settlement.getClosedAt())+". Bản ký được giữ để đối chiếu.");
    }
    /** Resolve lazy associations in this transaction; only scalar values may leave the service. */
    public record Overview(boolean required, boolean signingAllowed, String blockedReason, String signingContractId,String leaseContractId,String obligation) {
        public Overview(boolean required,boolean allowed,String reason,String signingId){this(required,allowed,reason,signingId,null,null);}
    }

    @Transactional(readOnly=true)
    public Overview overview(String rentalId, String actor) {
        var rental=participant(rentalId,actor);
        var found=find(rentalId);
        boolean completed=found.filter(c->c.getStatus()==ContractStatus.CLOSED).isPresent();
        boolean exempt=isExempt(rental);
        boolean amountKnown=rental.getDepositAmount()!=null && rental.getDepositAmount().signum()>=0;
        boolean eligible=!completed&&rental.getStatus()==RentalRequestStatus.ACCEPTED
            && rental.getResolutionWorkflowId()==null && rental.getCancellationRequestedAt()==null && rental.getListing()!=null
            && rental.getListing().getOperationalStatus()==ListingStatus.RESERVED;
        boolean expired=found.filter(c->c.getStatus()==ContractStatus.TENANT_SIGNATURE_PENDING
            && c.getTenantSigningDueAt()!=null && !time.now().isBefore(c.getTenantSigningDueAt())).isPresent();
        String blocked=completed?"Hợp đồng cọc đã hoàn tất cùng quyết toán hợp đồng thuê. Bản ký và bằng chứng blockchain được giữ để tra cứu."
            :exempt?"Không yêu cầu đặt cọc: bỏ qua hợp đồng cọc, tiếp tục thanh toán tiền thuê và ký hợp đồng thuê."
            :!amountKnown?"Chưa xác định được số tiền cọc đã thống nhất; cần đối soát hồ sơ trước khi ký."
            :rental.getDefaultCompletedAt()!=null?"Hợp đồng cọc đã chấm dứt do lỗi bên thuê: không hoàn tất nghĩa vụ đúng hạn. Bản đã ký được giữ để tra cứu."
            :!eligible?"Hồ sơ đã chuyển bước hoặc đang chờ hủy/đối soát. Tài liệu đã ký vẫn được giữ để tra cứu."
            :expired?"Hết hạn ký cọc; chủ nhà cần mở lại hạn ký. Tiền đã xác nhận không bị đảo.":null;
        var lease=contracts.findByRentalRequestId(rentalId).orElse(null);
        var ledger=ledgers.findByRentalRequestId(rentalId).orElse(null);
        String obligation=ledger!=null&&Set.of(DepositStatus.REFUND_DUE,DepositStatus.REFUNDED,DepositStatus.RETAINED_BY_LANDLORD,DepositStatus.DISPUTED).contains(ledger.getStatus())?ledger.getStatus().name()
            :completed||lease!=null&&lease.getStatus()==ContractStatus.CLOSED?"ENDED"
            :lease!=null&&lease.getSignedAt()!=null?"TRANSFERRED_TO_LEASE"
            :rental.getStatus()==RentalRequestStatus.ACCEPTED?"RESERVATION_PENDING":"ENDED";
        return new Overview(!exempt,
            !exempt&&amountKnown&&eligible&&!expired,blocked,found.map(Contract::getId).orElse(null),lease==null?null:lease.getId(),obligation);
    }
    /** Zero-deposit exemption; no synthetic receipt or deposit signing document. */
    @Transactional(readOnly=true)
    public boolean signedOrExempt(RentalRequest r) {
        if(isExempt(r))return true;
        return find(r.getId()).filter(c->c.getStatus()==ContractStatus.ACTIVE && c.getSignedAt()!=null).isPresent();
    }

    @Transactional
    public Contract createAutomatically(String rentalId) {
        var r=rentals.findByIdForUpdate(rentalId).orElseThrow();
        if(isExempt(r))return null;
        var existing=find(rentalId); if(existing.isPresent())return existing.get();
        if(r.getStatus()!=RentalRequestStatus.ACCEPTED || r.getCancellationRequestedAt()!=null
            || r.getListing()==null || r.getListing().getOperationalStatus()!=ListingStatus.RESERVED
            || r.getDepositAmount()==null || r.getDepositAmount().signum()<=0)return null;
        var ledger=ledgers.findByRentalRequestId(rentalId).orElse(null);
        if(ledger==null || ledger.getStatus()!=DepositStatus.HELD || ledger.getHeldAmount()==null || ledger.getHeldAmount().signum()<=0)return null;
        var payment=payments.findById(ledger.getInitialPaymentRequestId()).orElseThrow();
        if(payment.getStatus()!=PaymentStatus.CONFIRMED)return null;
        DepositPaymentAllocation allocation;
        try { allocation=DepositPaymentAllocation.verify(r,payment,ledger,lines.findByPaymentRequestIdOrderBySortOrderAsc(payment.getId())); }
        catch(IllegalStateException inconsistent) { throw invalid(inconsistent.getMessage()); }
        var published=templates.findPublishedDepositVersions(r.getListing().getCategory());
        if(published.size()!=1)throw invalid("Cần admin phát hành đúng một mẫu hợp đồng cọc cho loại nhà này. Không chuyển tiền thêm.");
        var template=published.getFirst();
        String number="DC-"+time.today().format(DateTimeFormatter.BASIC_ISO_DATE)+"-"+UUID.randomUUID().toString().substring(0,8).toUpperCase();
        if(r.getListingSnapshot()==null || r.getListingSnapshot().isBlank())throw invalid("Thiếu bản chụp tài sản tại thời điểm chấp nhận yêu cầu thuê; không dùng bài đăng hiện tại để thay lịch sử.");
        partyKyc.require(r.getOwnerId(),r.getRenterId(),CurrentUser.optionalUserId().orElse(null));
        var snapshots=builder.build(r,r.getListing(),payment);
        var frozen=build(r,payment,allocation,snapshots,number);
        var missing=DepositDataModel.missing(frozen,new DepositFieldCatalog(catalog),r.getListing().getCategory());
        if(!missing.isEmpty())throw invalid("Thiếu dữ liệu hợp đồng cọc: "+String.join(", ",missing)+". Bổ sung hồ sơ trước khi kết xuất.");
        for(String group:List.of("landlord","tenant")) {
            var party=(Map<?,?>)frozen.get(group);
            if(Set.of("Chủ nhà (Bên A)","Người thuê (Bên B)").contains(Objects.toString(party.get("fullName"),"")))throw invalid("Thiếu họ tên thật của bên ký.");
        }
        if(r.getListing().getCategory()!=ListingCategory.HOUSE && "Toàn bộ căn".equals(snapshots.getProperty().get("unitNumber")))
            throw invalid("Thiếu số căn hộ/phòng thực tế.");
        var envelope=contracts.save(Contract.builder().contractNumber(number).rentalRequestId(rentalId).listingId(r.getListing().getId())
            .landlordId(r.getOwnerId()).tenantId(r.getRenterId()).agreementKind(DepositFieldCatalog.KIND)
            .templateId(template.getTemplate().getId()).templateVersionId(template.getId()).status(ContractStatus.DRAFT)
            .rentalPaymentId(payment.getId()).paidAt(payment.getConfirmedAt()).paymentStatus(ContractPaymentStatus.PAID).build());
        String json=json(frozen);
        var revision=revisions.save(ContractRevision.builder().contract(envelope).revisionNumber(1).schemaVersion(3).templateVersionId(template.getId())
            .landlordSnapshot(json(snapshots.getLandlord())).tenantSnapshot(json(snapshots.getTenant())).propertySnapshot(json(snapshots.getProperty()))
            .leaseSnapshot(json(snapshots.getLease())).financialSnapshot(json(snapshots.getFinancial()))
            .initialPaymentSnapshot(json).chargesSnapshot("[]").equipmentSnapshot("[]").amenitiesSnapshot("[]").initialMetersSnapshot("{}").policiesSnapshot("{}")
            .revisionNote("D2: bản chụp cọc bất biến; ký riêng, không kích hoạt thuê.").build());
        envelope.setCurrentRevisionId(revision.getId());contracts.save(envelope);
        var d=new DepositAgreement();d.setRentalRequestId(rentalId);d.setSourcePaymentId(payment.getId());d.setSigningContractId(envelope.getId());
        d.setSnapshotJson(json);d.setSnapshotHash(ReservationPolicy.hash(json));d.setCapturedAt(time.now());agreements.save(d);
        audit(rentalId,"SYSTEM","DEPOSIT_AGREEMENT_CREATED","Đã lập hồ sơ cọc "+number+" từ khoản đã xác nhận; chưa phải hợp đồng thuê có hiệu lực.");
        return envelope;
    }
    private Map<String,Object> build(RentalRequest r,PaymentRequest p,DepositPaymentAllocation a,ContractDataBuilder.ContractSnapshots s,String number) {
        if(r.getReservationPolicyAcceptedAt()==null || r.getAcceptedAt()==null)throw invalid("Thiếu xác nhận điều kiện giữ chỗ.");
        String terms=r.getReservationPolicyText();
        // Only the exact legacy V1 text is reconstructed. Never apply the newer policy retroactively.
        if((terms==null||terms.isBlank()) && "RESERVATION_DEFAULT_V1".equals(r.getReservationPolicyVersion()))terms=ReservationPolicy.V1_TEXT;
        if(terms==null||terms.isBlank())throw invalid("Thiếu toàn văn điều kiện giữ chỗ đã chấp thuận.");
        if(r.getReservationPolicyHash()!=null && !r.getReservationPolicyHash().equals(ReservationPolicy.hash(terms)))throw invalid("Điều kiện giữ chỗ không khớp hash.");
        var model=new LinkedHashMap<String,Object>();
        model.put("landlord",s.getLandlord());model.put("tenant",s.getTenant());model.put("property",s.getProperty());model.put("lease",s.getLease());
        var rent=new LinkedHashMap<String,Object>();rent.put("amountNumber",s.getFinancial().get("amountNumber"));rent.put("amountWords",s.getFinancial().get("amountWords"));model.put("rent",rent);
        model.put("deposit",Map.of("amountNumber",ContractRenderService.formatVND(a.deposit()),"amountWords",VietnameseCurrencyTextConverter.toWords(a.deposit())));
        boolean cash=p.getPaymentMethod()==PaymentMethod.CASH;
        String next=p.getType()==PaymentType.RESERVATION_DEPOSIT
            ?"Đã xác nhận cọc giữ chỗ. Tiền thuê tháng đầu chưa nằm trong khoản thanh toán này; mở vào ngày bắt đầu thuê "+r.getMoveInDate().format(DATE)+". Xem hạn thực tế trên yêu cầu thanh toán được phát hành. Hai bên ký đủ hợp đồng cọc trước khi ký hợp đồng thuê."
            :"Đã xác nhận khoản gộp tiền thuê tháng đầu và cọc; không thanh toán lại hai khoản này. Hai bên ký đủ hợp đồng cọc rồi tiếp tục ký hợp đồng thuê.";
        model.put("depositAgreement",Map.of("number",number,"issuedAtText",STAMP.format(time.now()),"reservationTerms",terms,"nextStepsText",next));
        model.put("rentalRequest",Map.of("reference",r.getId(),"acceptedAtText",STAMP.format(r.getAcceptedAt()),"policyVersion",r.getReservationPolicyVersion(),"policyAcceptedAtText",STAMP.format(r.getReservationPolicyAcceptedAt())));
        model.put("depositPayment",Map.of("typeText",p.getType()==PaymentType.RESERVATION_DEPOSIT?"Cọc giữ chỗ":"Khoản ban đầu gồm tiền thuê và cọc",
            "totalAmountNumber",ContractRenderService.formatVND(p.getTotalAmount()),"rentComponentAmountNumber",ContractRenderService.formatVND(a.rent()),
            "confirmedAmountNumber",ContractRenderService.formatVND(a.deposit()),"confirmedAmountWords",VietnameseCurrencyTextConverter.toWords(a.deposit()),
            "payerReportedAt",stampOr(p.getPayerReportedAt(),p.getHandedAt()!=null?"Bên nhận xác nhận trực tiếp":MANUAL),
            "payeeConfirmedAt",stampOr(p.getPayeeConfirmedAt()!=null?p.getPayeeConfirmedAt():p.getConfirmedAt(),MANUAL),
            "confirmedAt",stampOr(p.getConfirmedAt(),MANUAL),"transferReference",cash?"Không áp dụng (tiền mặt)":Objects.toString(p.getTransferReference(),"")));
        var optional=new ArrayList<Map<String,String>>();
        for(var party:Map.of("landlord",s.getLandlord(),"tenant",s.getTenant()).entrySet()) {
            String side=party.getKey().equals("landlord")?"Bên A":"Bên B";
            row(optional,side+" - Email",party.getValue().get("email"));
        }
        row(optional,"Tầng",s.getProperty().get("floor"));row(optional,"Phạm vi thuê",s.getProperty().get("rentalScope"));
        if(cash)row(optional,"Phương thức thanh toán","Tiền mặt");
        else row(optional,"Mã ngân hàng do bên giao dịch cung cấp",p.getBankTransactionReference());
        model.put("depositOptionalRows",optional);
        return model;
    }
    /** A reconciled-as-received payment may have no payer declaration; say so instead of failing or inventing a time. */
    private static final String MANUAL="Không có khai báo của người trả; chủ nhà đối soát thủ công";
    private static String stampOr(Instant at,String fallback){return at==null?fallback:STAMP.format(at);}
    private void row(List<Map<String,String>> rows,String label,Object value){if(value!=null&&!value.toString().isBlank())rows.add(Map.of("label",label,"value",value.toString()));}
    private String json(Object o){try{return mapper.writeValueAsString(o);}catch(Exception e){throw new IllegalStateException("Không lưu được snapshot cọc",e);}}
    @Transactional(readOnly=true)
    public Map<String,Object> dataModel(Contract c) {
        var d=agreements.findBySigningContractId(c.getId()).orElseThrow(()->invalid("Thiếu snapshot cọc."));
        if(!d.getSnapshotHash().equals(ReservationPolicy.hash(d.getSnapshotJson())))throw invalid("Snapshot cọc không khớp hash.");
        try{return DepositDataModel.render(mapper.readValue(d.getSnapshotJson(),MAP));}catch(java.io.IOException e){throw new IllegalStateException(e);}
    }
    @Transactional
    public void validateSigning(Contract c) {
        var r=rentals.findByIdForUpdate(c.getRentalRequestId()).orElseThrow();
        if(isExempt(r))throw invalid("Hồ sơ không yêu cầu đặt cọc; không phát sinh bước ký hợp đồng cọc.");
        if(r.getStatus()!=RentalRequestStatus.ACCEPTED || r.getResolutionWorkflowId()!=null || r.getCancellationRequestedAt()!=null || r.getListing().getOperationalStatus()!=ListingStatus.RESERVED)throw invalid("Hồ sơ không còn cho phép ký cọc.");
        var d=agreements.findBySigningContractId(c.getId()).orElseThrow();
        var p=payments.findById(d.getSourcePaymentId()).orElseThrow();
        var ledger=ledgers.findByRentalRequestId(r.getId()).orElseThrow();
        if(p.getStatus()!=PaymentStatus.CONFIRMED || ledger.getStatus()!=DepositStatus.HELD)throw invalid("Khoản cọc cần đối soát trước khi ký.");
        if(c.getStatus()==ContractStatus.TENANT_SIGNATURE_PENDING && c.getTenantSigningDueAt()!=null&&!time.now().isBefore(c.getTenantSigningDueAt()))
            throw invalid("Đã hết hạn ký cọc; cần chủ nhà mở lại để ký, không tự xử lý mất cọc.");
        dataModel(c);
    }
    public void landlordSigned(Contract c){
        c.setTenantSigningDueAt(time.now().plus(Duration.ofHours(signingHours)));
        audit(c.getRentalRequestId(),c.getLandlordId(),"DEPOSIT_LANDLORD_SIGNED","Đã xác minh chữ ký chủ nhà trên hợp đồng cọc; mở cửa sổ khách ký.");
    }
    /** Runs inside the verified-signature transaction; never marks the listing rented. */
    public void bothSigned(Contract c) {
        audit(c.getRentalRequestId(),c.getTenantId(),"DEPOSIT_BOTH_SIGNED","Đã xác minh đủ hai chữ ký trên hợp đồng cọc; chưa kích hoạt thuê.");
        var rent=payments.findByRentalRequestIdAndType(c.getRentalRequestId(),PaymentType.INITIAL).orElse(null);
        if(rent!=null && rent.getStatus()==PaymentStatus.CONFIRMED) {
            rent.setContractDueAt(time.now().plus(Duration.ofHours(leaseSigningHours)));payments.save(rent);
        }
    }
    @Transactional public void reopen(String rentalId,String actor) {
        var r=participant(rentalId,actor);if(!actor.equals(r.getOwnerId()))throw invalid("Chỉ chủ nhà được mở lại hạn ký cọc.");
        r=rentals.findByIdForUpdate(rentalId).orElseThrow();
        if(isExempt(r))throw invalid("Hồ sơ không yêu cầu đặt cọc; không có hạn ký cọc cần mở lại.");
        if(r.getStatus()!=RentalRequestStatus.ACCEPTED || r.getCancellationRequestedAt()!=null || r.getListing()==null || r.getListing().getOperationalStatus()!=ListingStatus.RESERVED)
            throw invalid("Hồ sơ không còn cho phép mở lại hạn ký cọc.");
        var c=find(rentalId).orElseThrow();c=contracts.findByIdForUpdate(c.getId()).orElseThrow();
        if(c.getStatus()!=ContractStatus.TENANT_SIGNATURE_PENDING)throw invalid("Không có bước ký cọc cần mở lại.");
        partyKyc.require(r.getOwnerId(),r.getRenterId(),actor);
        c.setTenantSigningDueAt(time.now().plus(Duration.ofHours(signingHours)));contracts.save(c);
        signingNotices.signingTurn(c);
        audit(rentalId,actor,"DEPOSIT_SIGNING_REOPENED","Chủ nhà mở lại hạn khách ký hợp đồng cọc; không thay đổi xác nhận tiền.");
    }
    private void audit(String rentalId,String actor,String action,String note) {
        events.save(RentalOnboardingEvent.builder().rentalRequestId(rentalId).actorId(actor).action(action).note(note).occurredAt(time.now()).build());
    }
}
