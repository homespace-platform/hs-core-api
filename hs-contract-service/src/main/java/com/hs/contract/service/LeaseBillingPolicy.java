package com.hs.contract.service;

import com.hs.common.time.BillingTime;
import com.hs.contract.model.*;
import com.hs.contract.model.constant.ContractStatus;
import com.hs.contract.notification.TerminationNotificationWriter;
import com.hs.contract.repository.ContractRepository;
import com.hs.payment.model.constant.PaymentStatus;
import com.hs.payment.repository.DisputeCaseRepository;
import com.hs.payment.repository.PaymentRequestRepository;
import com.hs.payment.service.PaymentReminderPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.time.*;
import java.util.*;
import static com.hs.contract.notification.TerminationNotificationWriter.Event.*;

@Component @RequiredArgsConstructor
public class LeaseBillingPolicy implements PaymentReminderPolicy {
    private final ContractRepository contracts;
    private final PaymentRequestRepository payments;
    private final DisputeCaseRepository cases;
    private final BillingTime time;
    private final TerminationNotificationWriter notices;

    @Override public boolean paused(String contractId) {
        return contractId != null && contracts.findById(contractId)
                .map(c -> c.managementState().paused(time.today())).orElse(false);
    }

    /** Call while holding the lease lock, before issuing any new bill. Reads never count as activity. */
    void inspect(Contract c, List<MonthlyInvoice> history) {
        var m = c.managementState();
        if (c.getStatus()!=ContractStatus.ACTIVE) return;
        LeaseManagementService.continueIfExpired(c, cases, time.now(), notices);
        if (m.getManagementRequest()!=null && m.getManagementRespondBy()!=null
                && !time.now().isBefore(m.getManagementRespondBy()) && m.getManagementRemindedAt()==null) {
            notices.both(c, LEASE_MANAGEMENT_REMINDER);
            m.setManagementRemindedAt(time.now());
        }
        if (c.getAgreedEarlyEndExclusive()!=null
                || m.getPauseFrom()!=null && (m.getResumeFrom()==null || time.today().isBefore(m.getResumeFrom()))) return;
        var bills = history.stream().filter(b -> !b.isFinalCostSupplement() && b.getStatus()!=MonthlyInvoiceStatus.DRAFT)
                .sorted(Comparator.comparingInt(MonthlyInvoice::getPeriodIndex).reversed()).limit(2).toList();
        boolean inactive = bills.size()==2 && bills.get(0).getPeriodIndex()==bills.get(1).getPeriodIndex()+1
                && bills.stream().allMatch(b -> idle(b,m.getManagementActivityAt()))
                && !cases.existsByRentalRequestIdAndActiveKeyIsNotNull(c.getRentalRequestId())
                && !(c.getTerminationProposedAt()!=null && c.getTerminationCancelledAt()==null && c.getTerminationDeclinedAt()==null)
                && c.getMutualTerminationWorkflowId()==null;
        if (!inactive) {
            if (m.getInactivityWarningAt()!=null) {
                m.setInactivityWarningAt(null);
                m.record("WARNING_CLEARED", "SYSTEM", time.now());
            }
            return;
        }
        if (m.getInactivityWarningAt()==null) {
            m.setInactivityWarningAt(time.now());
            m.record("WARNING", "SYSTEM", time.now());
            c.setManagement(m);
            notices.both(c, LEASE_INACTIVITY_WARNING);
        } else if (!time.now().isBefore(m.getInactivityWarningAt().plus(Duration.ofDays(7)))) {
            m.archivePause();
            m.setPauseMode("PAUSED_INACTIVITY");
            m.setPauseFrom(time.today());
            m.setPauseIndex(bills.get(0).getPeriodIndex()+1);
            m.setInactivityWarningAt(null);
            m.clearRequest();
            m.record("PAUSE", "SYSTEM", time.now());
            for (var b : history) {
                if (b.getStatus()==MonthlyInvoiceStatus.DRAFT && m.skips(b.getPeriodIndex())) b.setStatus(MonthlyInvoiceStatus.CANCELLED);
            }
            notices.both(c, LEASE_MANAGEMENT_PAUSED);
        }
    }

    private boolean idle(MonthlyInvoice b, Instant activity) {
        if (b.getDueAt()==null || !b.getDueAt().isBefore(time.now()) || b.getTotalAmount()==null
                || b.getTotalAmount().signum()<=0 || b.getPaymentRequestId()==null || b.getIssuedAt()==null
                || activity!=null && !activity.isBefore(b.getIssuedAt())
                || !EnumSet.of(MonthlyInvoiceStatus.UNPAID, MonthlyInvoiceStatus.OVERDUE, MonthlyInvoiceStatus.ROLLED_OVER).contains(b.getStatus()))
            return false;
        return payments.findById(b.getPaymentRequestId()).filter(p -> p.getPayerReportedAt()==null && p.getConfirmedAt()==null
                && p.getRejectedAt()==null && (p.getStatus()==PaymentStatus.AWAITING_TRANSFER || p.getStatus()==PaymentStatus.OVERDUE
                    || b.getStatus()==MonthlyInvoiceStatus.ROLLED_OVER && p.getStatus()==PaymentStatus.CANCELLED)).isPresent();
    }
}
