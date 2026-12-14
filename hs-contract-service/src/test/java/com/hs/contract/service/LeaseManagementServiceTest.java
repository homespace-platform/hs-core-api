package com.hs.contract.service;

import com.hs.common.advice.entity.AppException;
import com.hs.common.time.BillingTime;
import com.hs.contract.model.*;
import com.hs.contract.model.constant.ContractStatus;
import com.hs.contract.notification.TerminationNotificationWriter;
import com.hs.contract.repository.ContractRepository;
import com.hs.listing.model.RentalRequest;
import com.hs.listing.repository.RentalRequestRepository;
import com.hs.payment.model.PaymentRequest;
import com.hs.payment.model.constant.PaymentStatus;
import com.hs.payment.repository.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LeaseManagementServiceTest {
    final ContractRepository contracts = mock(ContractRepository.class);
    final RentalRequestRepository rentals = mock(RentalRequestRepository.class);
    final ContractLifecycleService lifecycle = mock(ContractLifecycleService.class);
    final TerminationNotificationWriter notices = mock(TerminationNotificationWriter.class);
    final BillingTime time = mock(BillingTime.class);
    final DisputeCaseRepository cases = mock(DisputeCaseRepository.class);
    final LeaseManagementService service = new LeaseManagementService(contracts,rentals,lifecycle,notices,time,cases);
    final Contract c = Contract.builder().id("lease").rentalRequestId("rental").landlordId("L").tenantId("T").status(ContractStatus.ACTIVE).build();
    final Instant now = Instant.parse("2026-04-08T04:00:00Z");

    @BeforeEach void setup() {
        when(time.today()).thenReturn(LocalDate.of(2026,4,8));
        when(time.now()).thenReturn(now);
        when(contracts.findById("lease")).thenReturn(Optional.of(c));
        when(contracts.findByIdForUpdate("lease")).thenReturn(Optional.of(c));
        when(rentals.findById("rental")).thenReturn(Optional.of(RentalRequest.builder()
                .moveInDate(LocalDate.of(2026,1,31)).leaseMonths(12).build()));
    }
    LeaseManagementService.View act(String actor,String action,long rev) {
        return service.act("lease",actor,action,new LeaseManagementService.Change(rev,"case",null,null));
    }
    @Test void stopAndResumeNeedDifferentActorsAndPreserveCalendar() {
        assertThrows(AppException.class,()->service.get("lease","X"));
        assertThrows(AppException.class,()->act("X","REQUEST_STOP",0));
        assertEquals("STOP_REQUESTED",act("L","REQUEST_STOP",0).status());
        assertThrows(AppException.class,()->act("L","APPROVE_STOP",1));
        assertThrows(AppException.class,()->act("T","APPROVE_STOP",0));
        assertEquals(LocalDate.of(2026,4,30),act("T","APPROVE_STOP",1).effectiveOn());
        assertFalse(c.getManagement().skips(2));
        assertTrue(c.getManagement().skips(3));
        when(time.today()).thenReturn(LocalDate.of(2026,5,27));
        assertEquals("EXTERNAL_MANAGEMENT",act("T","REQUEST_RESUME",2).status());
        when(lifecycle.metered(c,"PER_KWH")).thenReturn(true);
        assertThrows(AppException.class,()->act("L","APPROVE_RESUME",3));
        var response=service.act("lease","L","APPROVE_RESUME",
                new LeaseManagementService.Change(3L,null,BigDecimal.TEN,null));
        assertEquals(LocalDate.of(2026,5,31),response.effectiveOn());
        when(time.today()).thenReturn(LocalDate.of(2026,6,1));
        assertEquals("MANAGED",service.get("lease","L").status());
        act("T","REQUEST_STOP",4);
        assertTrue(c.getManagement().skips(3));
        assertFalse(c.getManagement().skips(4));
        assertEquals(ContractStatus.ACTIVE,c.getStatus());
    }
    @Test void onlyWinnerChoosesAndMayContinueWithoutForfeitingDeposit() {
        var m = c.managementState();
        m.setLeaseWinner("TENANT");m.setWinnerComplaintId("case");c.setManagement(m);
        assertThrows(AppException.class,()->act("L","TERMINATE",0));
        assertThrows(AppException.class,()->service.act("lease","T","TERMINATE",
                new LeaseManagementService.Change(0L,"old",null,null)));
        assertFalse(act("T","CONTINUE_LEASE",0).actions().contains("TERMINATE"));
        assertThrows(AppException.class,()->act("T","TERMINATE",1));
        verify(lifecycle,never()).terminateByDecision(any(),any());
    }
    @Test void handoverOnlyOnceByOwnerAfterTermination() {
        assertThrows(AppException.class,()->act("L","HANDOVER",0));
        c.setStatus(ContractStatus.TERMINATED);
        var m=c.managementState();m.setWinnerChoice("TERMINATE");c.setManagement(m);
        assertThrows(AppException.class,()->act("T","HANDOVER",0));
        act("L","HANDOVER",0);
        assertThrows(AppException.class,()->act("L","HANDOVER",1));
        verify(lifecycle).handoverByDecision(c);
    }

    final PaymentRequestRepository payments = mock(PaymentRequestRepository.class);
    final LeaseBillingPolicy policy = new LeaseBillingPolicy(contracts,payments,cases,time,notices);
    @Test void deadlineAppliesBeforeSchedulerAndContinuationIsRecordedOnce() {
        var m=c.managementState();
        m.setLeaseWinner("TENANT"); m.setWinnerComplaintId("case"); c.setManagement(m);
        when(cases.findById("case")).thenReturn(java.util.Optional.of(
                com.hs.payment.model.DisputeCase.builder().resolvedAt(now).build()));
        Instant end=now.plus(Duration.ofDays(7));
        when(time.now()).thenReturn(end.minusSeconds(1));
        assertEquals(end,service.get("lease","T").winnerChoiceDueAt());
        assertTrue(service.get("lease","T").actions().contains("TERMINATE"));
        when(time.now()).thenReturn(end);
        assertThrows(AppException.class,()->act("T","TERMINATE",0));
        assertEquals("CONTINUE_LEASE",service.get("lease","L").winnerChoice());
        policy.inspect(c,java.util.List.of());
        policy.inspect(c,java.util.List.of());
        assertEquals(1,m.revision());
        assertEquals(end,m.getWinnerChoiceAt());
        assertEquals(ContractStatus.ACTIVE,c.getStatus());
        verify(notices).both(c,TerminationNotificationWriter.Event.LEASE_DECISION_CONTINUED);
    }
    MonthlyInvoice overdue(int index) {
        var id="payment"+index;
        when(payments.findById(id)).thenReturn(Optional.of(PaymentRequest.builder().status(PaymentStatus.OVERDUE).build()));
        return MonthlyInvoice.builder().periodIndex(index).status(MonthlyInvoiceStatus.OVERDUE).issuedAt(now.minusSeconds(30000))
                .totalAmount(BigDecimal.TEN).dueAt(now.minusSeconds(600)).paymentRequestId(id).build();
    }
    @Test void twoAdjacentPeriodsThenSevenFullDaysWithNoPayment() {
        var bills=List.of(overdue(1),overdue(0));
        policy.inspect(c,List.of(bills.getFirst()));
        assertNull(c.getManagement());
        policy.inspect(c,bills);
        assertEquals(now,c.getManagement().getInactivityWarningAt());
        when(time.now()).thenReturn(now.plus(Duration.ofDays(7)).minusSeconds(1));
        policy.inspect(c,bills);
        assertFalse(policy.paused("lease"));
        when(time.now()).thenReturn(now.plus(Duration.ofDays(7)));
        policy.inspect(c,bills);
        assertTrue(policy.paused("lease"));
        assertTrue(c.getManagement().skips(2));
        assertEquals(ContractStatus.ACTIVE,c.getStatus());
        verify(notices,times(2)).both(eq(c),any());
    }
    @Test void paymentOrPartyResponseCancelsWarning() {
        var bills=List.of(overdue(0),overdue(1));
        policy.inspect(c,bills);
        act("L","KEEP_ACTIVE",1);
        policy.inspect(c,bills);
        assertNull(c.getManagement().getInactivityWarningAt());
        c.getManagement().setManagementActivityAt(null);
        policy.inspect(c,bills);
        payments.findById("payment1").orElseThrow().setPayerReportedAt(now);
        when(time.now()).thenReturn(now.plus(Duration.ofDays(8)));
        policy.inspect(c,bills);
        assertFalse(policy.paused("lease"));
        assertNull(c.getManagement().getInactivityWarningAt());
    }
}
