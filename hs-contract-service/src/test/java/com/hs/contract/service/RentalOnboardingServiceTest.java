package com.hs.contract.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hs.common.advice.entity.AppException;
import com.hs.common.time.BillingTime;
import com.hs.contract.model.Contract;
import com.hs.contract.model.constant.ContractStatus;
import com.hs.contract.repository.*;
import com.hs.contract.service.engine.ContractDataBuilder;
import com.hs.listing.model.*;
import com.hs.listing.model.constant.*;
import com.hs.listing.repository.*;
import com.hs.listing.service.*;
import com.hs.payment.model.PaymentRequest;
import com.hs.payment.model.constant.*;
import com.hs.payment.repository.PaymentRequestRepository;
import com.hs.payment.service.PaymentRequestService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@ExtendWith(MockitoExtension.class) @MockitoSettings(strictness=Strictness.LENIENT)
class RentalOnboardingServiceTest {
    @Mock RentalRequestRepository rentals; @Mock RentalStartChangeRepository changes;
    @Mock RentalOnboardingEventRepository events; @Mock PaymentRequestRepository payments;
    @Mock PaymentRequestService paymentService; @Mock ContractRepository contracts;
    @Mock ContractRevisionRepository revisions; @Mock ParkingReservationService parking;
    @Mock com.hs.payment.repository.DepositRecordRepository deposits;
    @Mock SignatureRequestRepository signatures; @Mock ContractDocumentRepository documents;
    @Mock ListingStatusService listingStatus; @Mock RentalCostCalculator calculator;
    @Mock ListingRepository listings; @Mock PropertyBranchRepository branches;
    @Mock BillingTime time; @Spy ObjectMapper mapper=new ObjectMapper();
    @Mock ContractDataBuilder builder; @Mock PlatformTransactionManager transactions;
    @Mock ContractTemplateVersionRepository draftTemplates;
    @Mock com.hs.payment.service.DepositLedgerService depositLedger;
    @Mock com.hs.listing.notification.RentalRequestNotificationWriter notifications;
    @InjectMocks RentalOnboardingService service;
    Instant now; RentalRequest rental; PaymentRequest deposit;
    @BeforeEach void setup() {
        org.springframework.test.util.ReflectionTestUtils.setField(service,"depositLedger",depositLedger);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"entityManager",mock(jakarta.persistence.EntityManager.class));
        now=Instant.parse("2026-10-21T03:00:00Z");
        when(time.now()).thenAnswer(i->now);when(time.today()).thenAnswer(i->now.atZone(BillingTime.ZONE).toLocalDate());
        rental=RentalRequest.builder().id("rental").ownerId("owner").renterId("tenant").status(RentalRequestStatus.ACCEPTED)
            .moveInDate(LocalDate.of(2026,11,1)).leaseMonths(3).monthlyRentPrice(new BigDecimal("5000000"))
            .depositAmount(new BigDecimal("10000000")).listing(Listing.builder().id("listing").status(ListingStatus.RESERVED).build()).build();
        deposit=PaymentRequest.builder().id("deposit").rentalRequestId("rental").type(PaymentType.RESERVATION_DEPOSIT)
            .status(PaymentStatus.CONFIRMED).totalAmount(new BigDecimal("10000000")).confirmedAt(now).build();
        when(rentals.findByIdForUpdate("rental")).thenReturn(Optional.of(rental));
        when(payments.findByRentalRequestIdAndType("rental",PaymentType.RESERVATION_DEPOSIT)).thenReturn(Optional.of(deposit));
        when(changes.save(any())).thenAnswer(i->i.getArgument(0));
        when(listings.findByIdForUpdate("listing")).thenReturn(Optional.of(rental.getListing()));
    }
    private PaymentRequest rent(PaymentStatus status) {
        var p=PaymentRequest.builder().id("rent").rentalRequestId("rental").type(PaymentType.INITIAL).status(status)
            .totalAmount(new BigDecimal("5000000")).confirmedAt(status==PaymentStatus.CONFIRMED?now:null).build();
        when(payments.findByRentalRequestIdAndType("rental",PaymentType.INITIAL)).thenReturn(Optional.of(p));return p;
    }
    private void exemptWithoutDepositPayment() {
        rental.setDepositAmount(BigDecimal.ZERO);
        rental.getListing().setDepositType(DepositType.NONE);
        when(payments.findByRentalRequestIdAndType("rental",PaymentType.RESERVATION_DEPOSIT)).thenReturn(Optional.empty());
        org.springframework.test.util.ReflectionTestUtils.setField(service,"depositAgreements",mock(com.hs.contract.deposit.DepositAgreementService.class));
    }

    @Test void readOnlyLeaseSigningKeepsTheOldActorAndExclusiveDeadline() {
        exemptWithoutDepositPayment();
        now = Instant.parse("2026-10-31T17:00:00Z");
        var lease = Contract.builder().id("lease").status(ContractStatus.DRAFT).build();
        var rent = rent(PaymentStatus.CONFIRMED);
        Instant due = now.plusSeconds(3600);
        rent.setContractDueAt(due);
        when(rentals.findById("rental")).thenReturn(Optional.of(rental));
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(lease));
        var facts = new RentalOnboardingService.SigningFacts(true, false, true, rental.getMoveInDate(),
                BigDecimal.ZERO, null, rent, null, lease);

        assertTrue(service.landlordSigningStep(facts, now.minusNanos(1)).isEmpty());
        assertEquals(new RentalOnboardingService.NextAction("LANDLORD",
                RentalOnboardingService.NextActionCode.SIGN_LEASE_LANDLORD, due), service.get("rental", "owner").nextAction());
        assertEquals(service.get("rental", "owner").nextAction(), service.landlordSigningStep(facts, now).orElseThrow());
        lease.setStatus(ContractStatus.TENANT_SIGNATURE_PENDING);
        assertEquals(RentalOnboardingService.NextActionCode.SIGN_LEASE_TENANT, service.get("rental", "tenant").nextAction().code());
        assertTrue(service.landlordSigningStep(facts, now).isEmpty());
        now = due;
        assertFalse(service.get("rental", "tenant").canSign());
        assertEquals(RentalOnboardingService.NextActionCode.SIGNING_OVERDUE, service.get("rental", "owner").nextAction().code());
        verify(rentals, never()).findByIdForUpdate(any());
        verify(contracts, never()).save(any());
    }

    @Test void readOnlyRecoveryStepsAgreeWithTheOnboardingScreen() {
        exemptWithoutDepositPayment();
        now = Instant.parse("2026-10-31T17:00:00Z");
        var lease = Contract.builder().id("lease").status(ContractStatus.DRAFT).build();
        var rent = rent(PaymentStatus.CONFIRMED);
        rent.setContractDueAt(now);
        when(rentals.findById("rental")).thenReturn(Optional.of(rental));
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(lease));
        var facts = new RentalOnboardingService.SigningFacts(true, false, true, rental.getMoveInDate(),
                BigDecimal.ZERO, null, rent, null, lease);
        assertTrue(service.landlordSigningOverdue(facts, now.minusNanos(1)).isEmpty());
        assertEquals(new RentalOnboardingService.OverdueSigning(lease, now),
                service.landlordSigningOverdue(facts, now).orElseThrow());
        assertEquals(RentalOnboardingService.NextActionCode.SIGNING_OVERDUE,
                service.get("rental", "owner").nextAction().code());

        rent.setStatus(PaymentStatus.REJECTED);
        assertTrue(service.landlordSigningOverdue(facts, now).isEmpty());
        assertEquals(service.get("rental", "owner").nextAction(), RentalOnboardingService
                .landlordDecisionStep(true, false, false, null, rent, now).orElseThrow());
        rental.setCancellationRequestedAt(now);
        assertEquals(service.get("rental", "owner").nextAction(), RentalOnboardingService
                .landlordDecisionStep(true, false, true, null, rent, now).orElseThrow());
        assertTrue(RentalOnboardingService.landlordDecisionStep(true, true, true, null, rent, now).isEmpty());
    }

    @Test void legacyFinalNoticeStillGivesTheTenantTimeToSignBeforeOwnerReopen() {
        exemptWithoutDepositPayment();
        now = Instant.parse("2026-11-01T04:00:00Z");
        var oldDue = now.minusSeconds(60);
        var responseDue = now.plusSeconds(3600);
        var lease = Contract.builder().id("lease").status(ContractStatus.TENANT_SIGNATURE_PENDING)
                .currentRevisionId("revision").tenantSigningDueAt(oldDue).build();
        var revision = com.hs.contract.model.ContractRevision.builder().id("revision").build();
        var rent = rent(PaymentStatus.CONFIRMED);
        rent.setContractDueAt(oldDue);
        when(rentals.findById("rental")).thenReturn(Optional.of(rental));
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(lease));
        when(revisions.findById("revision")).thenReturn(Optional.of(revision));
        rental.setDefaultNoticeAt(oldDue);
        rental.setDefaultNoticeKind("TENANT_SIGNING");
        rental.setDefaultRespondBy(responseDue);
        rental.setDefaultNoticeFingerprint(String.join(":", "TENANT_SIGNING", revision.getId(),
                ContractPreviewIdentity.fingerprint(revision, "INTERNAL"), oldDue.toString(), rent.getId(),
                String.valueOf(rent.getDueAt()), oldDue.toString(), rent.getStatus().name()));
        var facts = new RentalOnboardingService.SigningFacts(true, false, true, rental.getMoveInDate(),
                BigDecimal.ZERO, null, rent, null, lease);

        var original = service.get("rental", "owner");
        assertEquals(responseDue, original.signingDueAt());
        assertEquals("TENANT", original.nextAction().actor());
        assertTrue(service.landlordSigningOverdue(facts, now).isEmpty());

        now = responseDue;
        assertFalse(service.get("rental", "tenant").canSign());
        assertEquals(new RentalOnboardingService.OverdueSigning(lease, responseDue),
                service.landlordSigningOverdue(facts, now).orElseThrow());
    }

    @Test void completedLeaseShowsTheSignedEarlyEndInsteadOfTheOriginalReservationEnd() {
        rental.setStatus(RentalRequestStatus.COMPLETED);
        rental.setMoveInDate(LocalDate.of(2026,11,17));
        var lease=Contract.builder().id("lease").status(ContractStatus.ACTIVE).signedAt(now)
            .effectiveLeaseMonths(6).agreedEarlyEndExclusive(LocalDate.of(2026,12,17)).build();
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(lease));
        for(String actor:List.of("owner","tenant")) {
            var view=service.refresh("rental",actor);
            assertEquals(LocalDate.of(2026,11,17),view.startsOn());
            assertEquals(LocalDate.of(2026,12,17),view.endExclusive());
            assertEquals(LocalDate.of(2027,2,17),view.originalEndExclusive());
            assertEquals("EARLY_EXIT",view.leaseTermSource());
        }
        assertEquals(3,rental.getLeaseMonths());
        verify(contracts,never()).save(any());verifyNoInteractions(documents,signatures,parking);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={1,6})
    void signedTermAdjustmentsAndRenewalsReplaceTheReservationEnd(int months) {
        rental.setStatus(RentalRequestStatus.COMPLETED);
        var lease=Contract.builder().id("lease").status(ContractStatus.ACTIVE).signedAt(now)
            .effectiveLeaseMonths(months).build();
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(lease));
        for(String actor:List.of("owner","tenant")) {
            var view=service.refresh("rental",actor);
            assertEquals(rental.getMoveInDate().plusMonths(months),view.endExclusive());
            assertEquals(rental.getMoveInDate().plusMonths(3),view.originalEndExclusive());
            assertEquals("SIGNED_ADJUSTMENT",view.leaseTermSource());
        }
        assertEquals(3,rental.getLeaseMonths());verify(contracts,never()).save(any());
    }

    @Test void originalAndUnsignedLeaseTermsKeepTheReservationEnd() {
        var original=service.refresh("rental","tenant");
        assertEquals(LocalDate.of(2027,2,1),original.endExclusive());
        assertEquals(original.endExclusive(),original.originalEndExclusive());assertNull(original.leaseTermSource());
        var lease=Contract.builder().id("lease").status(ContractStatus.TENANT_SIGNATURE_PENDING)
            .effectiveLeaseMonths(1).agreedEarlyEndExclusive(LocalDate.of(2026,12,1)).build();
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(lease));
        var unsigned=service.refresh("rental","owner");
        assertEquals(original.endExclusive(),unsigned.endExclusive());assertNull(unsigned.leaseTermSource());
    }
    @Test void exemptFutureRentalSkipsDepositWithoutNeedingAZeroValueReceipt() {
        exemptWithoutDepositPayment();
        var view=service.refresh("rental","tenant");
        assertEquals("WAITING_START",view.stage());assertFalse(view.depositAgreementRequired());
        assertTrue(view.message().contains("bỏ qua hợp đồng cọc"));assertTrue(view.canRequestEarlierStart());
        assertFalse(view.canSign());assertFalse(view.canPrepareContract());assertTrue(view.payments().isEmpty());
        assertNull(view.depositAgreementContractId());verify(paymentService,never()).createFirstRent(any(),any(),any());
    }
    @Test void exemptRentalOpensOnlyFirstRentOnTheOriginalStartDate() {
        exemptWithoutDepositPayment();now=Instant.parse("2026-10-31T17:00:00Z");
        when(paymentService.createFirstRent(eq(rental),any(),any())).thenAnswer(call->rent(PaymentStatus.AWAITING_TRANSFER));
        var view=service.refresh("rental","tenant");
        assertEquals("AWAITING_FIRST_RENT",view.stage());assertFalse(view.canSign());assertFalse(view.depositAgreementRequired());
        verify(paymentService).createFirstRent(rental,Instant.parse("2026-10-31T17:00:00Z"),Instant.parse("2026-11-01T17:00:00Z"));
        service.refresh("rental","tenant");verify(paymentService,times(1)).createFirstRent(any(),any(),any());
    }
    @Test void exemptSameDayRentalStillNeedsActualRentReceiptBeforeLeaseSigning() {
        exemptWithoutDepositPayment();rental.setMoveInDate(time.today());
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(Contract.builder().id("lease").status(ContractStatus.TENANT_SIGNATURE_PENDING).build()));
        var rent=rent(PaymentStatus.AWAITING_TRANSFER);
        assertEquals("AWAITING_FIRST_RENT",service.refresh("rental","tenant").stage());
        assertThrows(AppException.class,()->service.validateSigning("rental","tenant"));
        rent.setStatus(PaymentStatus.TRANSFER_REPORTED);
        assertEquals("AWAITING_RENT_CONFIRMATION",service.refresh("rental","tenant").stage());
        assertThrows(AppException.class,()->service.validateSigning("rental","tenant"));
        rent.setStatus(PaymentStatus.CONFIRMED);rent.setConfirmedAt(now);
        var ready=service.refresh("rental","tenant");
        assertEquals("READY_TO_SIGN",ready.stage());assertTrue(ready.canSign());assertFalse(ready.depositAgreementRequired());
        assertDoesNotThrow(()->service.validateSigning("rental","tenant"));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=PaymentStatus.class,names={"TRANSFER_REPORTED","REJECTED"})
    void exemptionDoesNotBypassAnUnresolvedRecordedDeposit(PaymentStatus status) {
        rental.setDepositAmount(BigDecimal.ZERO);deposit.setStatus(status);
        var waiting=service.refresh("rental","tenant");assertEquals("REQUIRES_REVIEW",waiting.stage());assertFalse(waiting.canRequestEarlierStart());
        rental.setMoveInDate(time.today());
        assertEquals("REQUIRES_REVIEW",service.refresh("rental","tenant").stage());
        verify(paymentService,never()).createFirstRent(any(),any(),any());
        rent(PaymentStatus.CONFIRMED);
        var view=service.refresh("rental","tenant");assertEquals("REQUIRES_REVIEW",view.stage());assertFalse(view.canSign());
    }
    @Test void paidWithoutPublishedTemplateExplainsTheBlockInsteadOfPretendingToGenerate() {
        rental.getListing().setCategory(ListingCategory.HOUSE);
        rent(PaymentStatus.CONFIRMED);
        var view=service.refresh("rental","owner");
        assertEquals("CONTRACT_TEMPLATE_REQUIRED",view.stage());
        assertTrue(view.message().contains("chưa có mẫu"));assertTrue(view.message().contains("quản trị viên"));
        assertFalse(view.message().contains("đang tự tạo"));
        when(draftTemplates.findCurrentPublishedSystemVersions(ListingCategory.HOUSE)).thenReturn(List.of(
            com.hs.contract.model.ContractTemplateVersion.builder().id("published").build()));
        assertEquals("PREPARING_CONTRACT",service.refresh("rental","tenant").stage());
        when(draftTemplates.countActiveSystemTemplates(ListingCategory.HOUSE)).thenReturn(2L);
        var duplicate=service.refresh("rental","owner");assertEquals("CONTRACT_TEMPLATE_REQUIRED",duplicate.stage());
        assertTrue(duplicate.message().contains("bị trùng"));
    }
    @Test void positiveDepositRequiresItsOwnSignatureBeforeLeaseSigning() {
        var agreementService=mock(com.hs.contract.deposit.DepositAgreementService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"depositAgreements",agreementService);
        when(agreementService.find("rental")).thenReturn(Optional.of(Contract.builder().id("deposit-doc").agreementKind("DEPOSIT").status(ContractStatus.DRAFT).build()));
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(Contract.builder().id("lease").status(ContractStatus.TENANT_SIGNATURE_PENDING).build()));
        rental.setMoveInDate(LocalDate.of(2026,10,21));rent(PaymentStatus.CONFIRMED);
        var blocked=service.refresh("rental","tenant");assertEquals("AWAITING_DEPOSIT_SIGNATURE",blocked.stage());
        assertFalse(blocked.canSign());assertNull(blocked.signingDueAt());assertEquals("deposit-doc",blocked.depositAgreementContractId());
        assertNull(blocked.defaultCase().eligibleKind());
        when(agreementService.signedOrExempt(rental)).thenReturn(true);
        assertTrue(service.refresh("rental","tenant").canSign());
    }
    private RentalStartChange pending() {
        var c=RentalStartChange.builder().id("change").rentalRequestId("rental").previousDate(rental.getMoveInDate())
            .requestedDate(LocalDate.of(2026,10,25)).status("REQUESTED").respondBy(now.plusSeconds(86400)).build();
        when(changes.findById("change")).thenReturn(Optional.of(c));
        when(changes.findByRentalRequestIdOrderByRequestedAtDesc("rental")).thenReturn(List.of(c));return c;
    }
    @Test void depositPaidBeforeMoveInNeverOpensRentOrSigning() {
        var v=service.refresh("rental","tenant");assertEquals("WAITING_START",v.stage());assertFalse(v.canPrepareContract());assertFalse(v.canSign());
        verify(paymentService,never()).createFirstRent(any(),any(),any());
    }
    @Test void openingBoundaryUsesVietnamMidnightAndOriginalDeadline() {
        now=Instant.parse("2026-10-31T17:00:00Z");
        var p=PaymentRequest.builder().id("rent").status(PaymentStatus.AWAITING_TRANSFER).build();
        when(paymentService.createFirstRent(eq(rental),any(),any())).thenReturn(p);
        service.refresh("rental","tenant");
        verify(paymentService).createFirstRent(rental,Instant.parse("2026-10-31T17:00:00Z"),Instant.parse("2026-11-01T17:00:00Z"));
    }
    @Test void strangerCannotInspectOrMutate() {assertThrows(AppException.class,()->service.refresh("rental","stranger"));verifyNoInteractions(paymentService);}
    @Test void tenantCanRequestEarlierStartButOwnerCannotImpersonateTenant() {
        service.requestEarlier("rental","tenant",new RentalOnboardingService.StartRequest(LocalDate.of(2026,10,25),"Nhận nhà sớm theo lịch mới"));
        verify(changes).save(argThat(c->c.getPreviousDate().equals(LocalDate.of(2026,11,1))&&c.getRequestedDate().equals(LocalDate.of(2026,10,25))));
        assertThrows(AppException.class,()->service.requestEarlier("rental","owner",new RentalOnboardingService.StartRequest(LocalDate.of(2026,10,25),"không đúng vai trò")));
    }
    @Test void approvalMovesBothLeaseDatesAndRechecksParking() {
        var c=pending();var v=service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(false,null));
        assertEquals("REJECTED",c.getStatus());assertEquals(LocalDate.of(2026,11,1),v.startsOn());verifyNoInteractions(parking);
        c.setStatus("REQUESTED");
        v=service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(true,null));
        assertEquals(LocalDate.of(2026,10,25),v.startsOn());assertEquals(LocalDate.of(2027,1,25),v.endExclusive());
        var order=inOrder(parking,calculator);order.verify(parking).releaseReservationsForRequest("rental");
        order.verify(calculator).calculate(any(),eq(LocalDate.of(2026,10,25)),eq(3),anyInt(),anyInt(),anyInt(),any());
        order.verify(parking).createHeldReservations(rental,rental.getListing(),null);
    }
    @Test void staleOrPastProposalCannotBeApproved() {
        var c=pending();c.setPreviousDate(LocalDate.of(2026,11,2));
        assertThrows(AppException.class,()->service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(true,null)));
        c.setPreviousDate(rental.getMoveInDate());c.setRequestedDate(LocalDate.of(2026,10,20));
        assertThrows(AppException.class,()->service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(true,null)));
    }
    @Test void earlierApprovalUpdatesDraftHandoverAlongWithCalendarAndKeepsOriginalRevision() throws Exception {
        pending();
        var c=Contract.builder().id("contract").currentRevisionId("original").status(ContractStatus.DRAFT).build();
        var original=com.hs.contract.model.ContractRevision.builder().id("original").contract(c).revisionNumber(1)
            .leaseSnapshot("{\"startDateText\":\"01/11/2026\",\"endDateText\":\"31/01/2027\",\"durationMonths\":3,\"durationText\":\"3 tháng\",\"handoverDateText\":\"01/11/2026\"}").build();
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(c));
        when(contracts.findByIdForUpdate("contract")).thenReturn(Optional.of(c));
        when(revisions.findById("original")).thenReturn(Optional.of(original));
        when(revisions.findMaxRevisionNumberByContractId("contract")).thenReturn(1);
        when(revisions.saveAndFlush(any())).thenAnswer(i->{com.hs.contract.model.ContractRevision next=i.getArgument(0);next.setId("updated");return next;});
        service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(true,null));
        var saved=org.mockito.ArgumentCaptor.forClass(com.hs.contract.model.ContractRevision.class);
        verify(revisions).saveAndFlush(saved.capture());
        var lease=mapper.readValue(saved.getValue().getLeaseSnapshot(),Map.class);
        assertEquals("25/10/2026",lease.get("startDateText"));assertEquals("25/10/2026",lease.get("handoverDateText"));
        assertEquals("24/01/2027",lease.get("endDateText"));assertEquals(3,lease.get("durationMonths"));
        assertTrue(original.getLeaseSnapshot().contains("01/11/2026"));assertEquals("updated",c.getCurrentRevisionId());
    }
    @Test void cancellationFreezesApprovalOfEarlierStart() {
        pending();rental.setCancellationRequestedAt(now);
        assertThrows(AppException.class,()->service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(true,null)));
        assertEquals(LocalDate.of(2026,11,1),rental.getMoveInDate());verifyNoInteractions(parking);
    }
    @Test void transferReportedIsNotAnotherRequestToPay() {deposit.setStatus(PaymentStatus.TRANSFER_REPORTED);assertEquals("AWAITING_DEPOSIT_CONFIRMATION",service.refresh("rental","tenant").stage());}
    @Test void signingRequiresBothPaymentsAndStartDate() {
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(Contract.builder().id("contract").status(ContractStatus.TENANT_SIGNATURE_PENDING).build()));
        rent(PaymentStatus.CONFIRMED);assertFalse(service.refresh("rental","tenant").canSign());
        rental.setMoveInDate(LocalDate.of(2026,10,21));assertTrue(service.refresh("rental","tenant").canSign());
        deposit.setStatus(PaymentStatus.TRANSFER_REPORTED);assertFalse(service.refresh("rental","tenant").canSign());
    }
    @Test void lateSigningRequiresExplicitReopening() {
        var p=rent(PaymentStatus.CONFIRMED);rental.setMoveInDate(LocalDate.of(2026,10,21));p.setContractDueAt(now.minusSeconds(1));
        assertFalse(service.refresh("rental","tenant").canSign());
        when(payments.findByRentalRequestIdAndTypeForUpdate("rental",PaymentType.INITIAL)).thenReturn(Optional.of(p));
        service.reopenSigning("rental","owner",new RentalOnboardingService.Cancellation("Đã đối soát đầy đủ hai bên"));assertTrue(p.getContractDueAt().isAfter(now));
    }
    @Test void signedOrSigningContractCannotChangeLeaseStart() {
        pending();when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(Contract.builder().id("contract").status(ContractStatus.TENANT_SIGNATURE_PENDING).build()));
        var existing=contracts.findByRentalRequestId("rental");
        when(contracts.findByIdForUpdate("contract")).thenReturn(existing);
        assertThrows(AppException.class,()->service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(true,null)));verifyNoInteractions(parking);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"2026-11-06T10:00:00,false","2026-11-10T10:00:00,true","2026-11-12T10:00:00,true"})
    void paidDepositAndUnpaidFirstRentRemainCancellableBeforeLeaseSigning(String current,boolean rentOpened) {
        now=LocalDateTime.parse(current).atZone(BillingTime.ZONE).toInstant();
        rental.setMoveInDate(LocalDate.of(2026,11,10));rental.setDepositAmount(new BigDecimal("1000000"));
        deposit.setTotalAmount(new BigDecimal("1000000"));
        deposit.setConfirmedAt(LocalDateTime.parse("2026-11-06T10:00:00").atZone(BillingTime.ZONE).toInstant());
        var agreements=mock(com.hs.contract.deposit.DepositAgreementService.class);
        var signedDeposit=Contract.builder().id("signed-deposit").agreementKind("DEPOSIT").status(ContractStatus.TENANT_SIGNATURE_PENDING).build();
        when(agreements.find("rental")).thenReturn(Optional.of(signedDeposit));when(agreements.signedOrExempt(rental)).thenReturn(true);when(contracts.findByIdForUpdate("signed-deposit")).thenReturn(Optional.of(signedDeposit));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"depositAgreements",agreements);
        PaymentRequest first=rentOpened?rent(PaymentStatus.AWAITING_TRANSFER):null;
        if(first!=null)when(payments.findByRentalRequestIdAndTypeForUpdate("rental",PaymentType.INITIAL)).thenReturn(Optional.of(first));
        when(payments.findByRentalRequestIdAndTypeForUpdate("rental",PaymentType.RESERVATION_DEPOSIT)).thenReturn(Optional.of(deposit));
        service.requestCancellation("rental","tenant",new RentalOnboardingService.Cancellation("Đề nghị hủy, chưa đóng tiền tháng đầu"));
        var view=service.decideCancellation("rental","owner",new RentalOnboardingService.Decision(true,null));
        verify(paymentService).createCancellationRefund(List.of(deposit));
        verify(paymentService,never()).createRefundObligation(any());
        assertEquals("CANCELLATION_REFUND_PENDING",view.stage());assertFalse(view.canSign());
        assertEquals(PaymentStatus.CONFIRMED,deposit.getStatus());assertEquals(ContractStatus.TENANT_SIGNATURE_PENDING,signedDeposit.getStatus());
        if(first!=null)assertEquals(PaymentStatus.CANCELLED,first.getStatus());
        verifyNoInteractions(parking);verify(listingStatus,never()).releaseReserved(any(),any(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=ContractStatus.class,names={"ACTIVE","TERMINATED","EXPIRED","CLOSED"})
    void aFormalLeaseThatHasAlreadyCompletedSigningCannotUsePreTenancyCancellation(ContractStatus state) {
        var lease=Contract.builder().id("lease").status(state).signedAt(now).build();
        when(contracts.findByRentalRequestId("rental")).thenReturn(Optional.of(lease));
        when(contracts.findByIdForUpdate("lease")).thenReturn(Optional.of(lease));
        assertFalse(service.refresh("rental","tenant").canRequestCancellation());
        assertThrows(AppException.class,()->service.requestCancellation("rental","tenant",new RentalOnboardingService.Cancellation("Đề nghị hủy sau khi hợp đồng đã ký đủ")));
        verify(paymentService,never()).createRefundObligation(any());
    }

    @Test void cancellationNeedsAgreementAndCreatesRefundRatherThanAutoTransfer() {
        service.requestCancellation("rental","tenant",new RentalOnboardingService.Cancellation("Hai bên thống nhất hủy thuê"));assertEquals(RentalRequestStatus.ACCEPTED,rental.getStatus());
        when(payments.findByRentalRequestIdAndTypeForUpdate("rental",PaymentType.RESERVATION_DEPOSIT)).thenReturn(Optional.of(deposit));
        var pending=service.decideCancellation("rental","owner",new RentalOnboardingService.Decision(true,null));
        verify(paymentService).createCancellationRefund(List.of(deposit));
        assertEquals("CANCELLATION_REFUND_PENDING",pending.stage());
        assertEquals(RentalRequestStatus.ACCEPTED,rental.getStatus());
        assertEquals(ListingStatus.RESERVED,rental.getListing().getStatus());
        assertFalse(pending.canSign());assertFalse(pending.canPrepareContract());assertFalse(pending.canRequestCancellation());
        assertThrows(AppException.class,()->service.decideCancellation("rental","owner",new RentalOnboardingService.Decision(false,null)));
        verifyNoInteractions(parking,listingStatus);
    }

    private static final String REASON="Đề nghị hủy hồ sơ thuê nhà";
    @Test void startChangeRequestApproveRejectWithdrawEachNotifyTheirExactSide() {
        service.requestEarlier("rental","tenant",new RentalOnboardingService.StartRequest(LocalDate.of(2026,10,25),"Nhận nhà sớm theo lịch mới"));
        verify(notifications).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_START_CHANGE_REQUESTED,com.hs.listing.notification.RentalRequestNotificationWriter.Side.OWNER);
        var c=pending();
        service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(false,null));
        verify(notifications).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_START_CHANGE_REJECTED,com.hs.listing.notification.RentalRequestNotificationWriter.Side.RENTER);
        c.setStatus("REQUESTED");
        service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(true,null));
        verify(notifications).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_START_CHANGE_APPROVED,com.hs.listing.notification.RentalRequestNotificationWriter.Side.RENTER);
        rental.setMoveInDate(LocalDate.of(2026,11,1));c.setStatus("REQUESTED");c.setPreviousDate(rental.getMoveInDate());
        service.withdrawEarlier("rental","change","tenant");
        verify(notifications).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_START_CHANGE_WITHDRAWN,com.hs.listing.notification.RentalRequestNotificationWriter.Side.OWNER);
        verifyNoMoreInteractions(notifications);
    }
    @Test void deniedStartChangeActionsNeverNotify() {
        pending();
        assertThrows(AppException.class,()->service.decideEarlier("rental","change","tenant",new RentalOnboardingService.Decision(true,null)));
        assertThrows(AppException.class,()->service.withdrawEarlier("rental","change","owner"));
        assertThrows(AppException.class,()->service.requestEarlier("rental","owner",new RentalOnboardingService.StartRequest(LocalDate.of(2026,10,25),"không đúng vai trò")));
        verifyNoInteractions(notifications);
    }
    @Test void failedApprovalAfterSideEffectsDoesNotLeaveANotification() {
        pending();doThrow(new IllegalStateException("capacity")).when(calculator).calculate(any(),any(),anyInt(),anyInt(),anyInt(),anyInt(),any());
        assertThrows(IllegalStateException.class,()->service.decideEarlier("rental","change","owner",new RentalOnboardingService.Decision(true,null)));
        verifyNoInteractions(notifications);
    }
    @Test void expiredStartChangeIsNotifiedToBothAsSystemOnlyOnTheActualTransition() {
        var c=pending();c.setRespondBy(now.minusSeconds(1));
        service.refresh("rental","tenant");
        assertEquals("EXPIRED",c.getStatus());assertEquals("SYSTEM",c.getDecidedBy());
        verify(notifications,times(1)).enqueueOthers(rental,"SYSTEM",com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_START_CHANGE_EXPIRED);
        service.refresh("rental","owner");service.refresh("rental","tenant"); // already terminal: nothing to transition again
        verify(notifications,times(1)).enqueueOthers(any(),anyString(),any());
        verifyNoMoreInteractions(notifications);
    }
    @Test void cancellationRequestAndOwnerRejectNotifyTheCounterpart() {
        service.requestCancellation("rental","tenant",new RentalOnboardingService.Cancellation(REASON));
        verify(notifications).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_CANCELLATION_REQUESTED,com.hs.listing.notification.RentalRequestNotificationWriter.Side.OWNER);
        service.decideCancellation("rental","owner",new RentalOnboardingService.Decision(false,"Chưa đồng ý"));
        verify(notifications).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_CANCELLATION_REJECTED,com.hs.listing.notification.RentalRequestNotificationWriter.Side.RENTER);
        assertNull(rental.getCancellationRequestedAt());verifyNoMoreInteractions(notifications);
    }
    @Test void refundRequiredApprovalIsPendingNeverACancelledEvent() {
        service.requestCancellation("rental","tenant",new RentalOnboardingService.Cancellation(REASON));
        when(payments.findByRentalRequestIdAndTypeForUpdate("rental",PaymentType.RESERVATION_DEPOSIT)).thenReturn(Optional.of(deposit));
        service.decideCancellation("rental","owner",new RentalOnboardingService.Decision(true,null));
        assertEquals(RentalRequestStatus.ACCEPTED,rental.getStatus());
        verify(notifications).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_CANCELLATION_REFUND_PENDING,com.hs.listing.notification.RentalRequestNotificationWriter.Side.RENTER);
        verify(notifications,never()).enqueue(any(),eq(com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_REQUEST_CANCELLED),any());
    }
    @Test void approvalWithNoMoneyToRefundIsTheActualCancellation() {
        service.requestCancellation("rental","tenant",new RentalOnboardingService.Cancellation(REASON));
        deposit.setTotalAmount(BigDecimal.ZERO); // nothing was received, so there is no refund obligation
        when(payments.findByRentalRequestIdAndTypeForUpdate("rental",PaymentType.RESERVATION_DEPOSIT)).thenReturn(Optional.of(deposit));
        service.decideCancellation("rental","owner",new RentalOnboardingService.Decision(true,null));
        assertEquals(RentalRequestStatus.CANCELLED_BY_RENTER,rental.getStatus());
        verify(notifications).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_REQUEST_CANCELLED,com.hs.listing.notification.RentalRequestNotificationWriter.Side.RENTER);
        verify(notifications,never()).enqueue(any(),eq(com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_CANCELLATION_REFUND_PENDING),any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=PaymentStatus.class,names={"TRANSFER_REPORTED","REJECTED","AWAITING_TRANSFER"})
    void cancellationBlocksOnlyAReportedTransferAndCancelsOtherUnconfirmedPayments(PaymentStatus status) {
        service.requestCancellation("rental","tenant",new RentalOnboardingService.Cancellation(REASON));
        deposit.setStatus(status);
        when(payments.findByRentalRequestIdAndTypeForUpdate("rental",PaymentType.RESERVATION_DEPOSIT)).thenReturn(Optional.of(deposit));
        var decision=new RentalOnboardingService.Decision(true,null);
        if(status==PaymentStatus.TRANSFER_REPORTED){
            assertThrows(AppException.class,()->service.decideCancellation("rental","owner",decision));assertEquals(status,deposit.getStatus());
        } else {
            service.decideCancellation("rental","owner",decision);assertEquals(PaymentStatus.CANCELLED,deposit.getStatus());
            assertEquals(RentalRequestStatus.CANCELLED_BY_RENTER,rental.getStatus());
        }
    }
    @Test void cancellationDecisionByWrongPartyOrWithoutRequestNotifiesNobody() {
        assertThrows(AppException.class,()->service.decideCancellation("rental","owner",new RentalOnboardingService.Decision(true,null)));
        assertThrows(AppException.class,()->service.requestCancellation("rental","owner",new RentalOnboardingService.Cancellation(REASON)));
        verifyNoInteractions(notifications);
    }
    @Test void reopeningSigningNotifiesRenterAndWrongActorDoesNot() {
        var p=rent(PaymentStatus.CONFIRMED);rental.setMoveInDate(LocalDate.of(2026,10,21));
        when(payments.findByRentalRequestIdAndTypeForUpdate("rental",PaymentType.INITIAL)).thenReturn(Optional.of(p));
        assertThrows(AppException.class,()->service.reopenSigning("rental","tenant",new RentalOnboardingService.Cancellation("Không phải chủ nhà")));
        verifyNoInteractions(notifications);
        service.reopenSigning("rental","owner",new RentalOnboardingService.Cancellation("Đã đối soát đầy đủ hai bên"));
        verify(notifications).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_SIGNING_WINDOW_REOPENED,com.hs.listing.notification.RentalRequestNotificationWriter.Side.RENTER);
    }
    @Test void reviewReopenOnlyNotifiesWhenTheDeadlineActuallyChanges() {
        var p=rent(PaymentStatus.REJECTED);
        when(payments.findById("rent")).thenReturn(Optional.of(p));
        rental.setHoldExpiresAt(now.plusSeconds(60));
        service.resolveReview("rental","rent","owner",new RentalOnboardingService.ReviewDecision(false,"Chưa nhận được tiền chuyển",null));
        assertEquals(now.plusSeconds(86400),rental.getHoldExpiresAt());
        verify(notifications,times(1)).enqueue(rental,com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_HOLD_EXTENDED,com.hs.listing.notification.RentalRequestNotificationWriter.Side.RENTER);
        p.setStatus(PaymentStatus.REJECTED); // same clock instant: reopening again yields the same deadline
        service.resolveReview("rental","rent","owner",new RentalOnboardingService.ReviewDecision(false,"Vẫn chưa nhận được tiền",null));
        verify(notifications,times(1)).enqueue(any(),eq(com.hs.listing.notification.RentalRequestNotificationWriter.Event.RENTAL_HOLD_EXTENDED),any());
    }
    @Test void receiptVerifiedOrDeniedReviewSendsNoRentalNotification() {
        var p=rent(PaymentStatus.REJECTED);when(payments.findById("rent")).thenReturn(Optional.of(p));
        var cash=new RentalOnboardingService.ReviewDecision(true,"Đã nhận đủ tiền mặt",PaymentMethod.CASH);
        assertThrows(AppException.class,()->service.resolveReview("rental","rent","owner",new RentalOnboardingService.ReviewDecision(true,"Đã nhận đủ tiền",null)));
        when(paymentService.blocked(p)).thenReturn(true);
        assertThrows(AppException.class,()->service.resolveReview("rental","rent","owner",cash));
        when(paymentService.blocked(p)).thenReturn(false);
        service.resolveReview("rental","rent","owner",cash);
        verify(paymentService).confirmLateReceipt(p,"owner",PaymentMethod.CASH);
        assertThrows(AppException.class,()->service.resolveReview("rental","rent","tenant",new RentalOnboardingService.ReviewDecision(false,"Không phải chủ nhà",null)));
        verifyNoInteractions(notifications);
    }

    @Test void depositTenantSigningActionTurnsIntoLandlordOverdueOnceTheWindowPassed() {
        var due=now.plusSeconds(3600);
        var doc=Contract.builder().id("deposit-doc").status(ContractStatus.TENANT_SIGNATURE_PENDING).tenantSigningDueAt(due).build();
        var open=service.tenantDepositSigning(doc);
        assertEquals("TENANT",open.actor());assertEquals(RentalOnboardingService.NextActionCode.SIGN_DEPOSIT_TENANT,open.code());assertEquals(due,open.dueAt());
        now=due; // the window is closed from the due instant on, same boundary as DepositAgreementService.validateSigning
        var late=service.tenantDepositSigning(doc);
        assertEquals("LANDLORD",late.actor());assertEquals(RentalOnboardingService.NextActionCode.SIGNING_OVERDUE,late.code());assertEquals(due,late.dueAt());
        doc.setTenantSigningDueAt(null); // no window recorded: unchanged behaviour, tenant still asked
        assertEquals(RentalOnboardingService.NextActionCode.SIGN_DEPOSIT_TENANT,service.tenantDepositSigning(doc).code());
    }
}
