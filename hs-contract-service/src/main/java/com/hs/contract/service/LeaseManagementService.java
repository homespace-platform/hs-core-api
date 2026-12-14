package com.hs.contract.service;

import com.hs.common.advice.entity.AppException;
import com.hs.common.time.BillingTime;
import com.hs.contract.advice.ContractErrorCode;
import com.hs.contract.deposit.DepositAgreementService;
import com.hs.contract.model.*;
import com.hs.contract.model.constant.ContractStatus;
import com.hs.contract.notification.TerminationNotificationWriter;
import com.hs.contract.repository.ContractRepository;
import com.hs.listing.repository.RentalRequestRepository;
import com.hs.payment.repository.DisputeCaseRepository;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static com.hs.contract.notification.TerminationNotificationWriter.Event.*;

@Service @RequiredArgsConstructor
public class LeaseManagementService {
    private final ContractRepository contracts;
    private final RentalRequestRepository rentals;
    private final ContractLifecycleService lifecycle;
    private final TerminationNotificationWriter notices;
    private final BillingTime time;
    private final DisputeCaseRepository cases;

    public record Change(@NotNull @PositiveOrZero Long revision, @Size(max=36) String complaintId,
                         @PositiveOrZero @Digits(integer=12,fraction=3) BigDecimal electricityStart,
                         @PositiveOrZero @Digits(integer=12,fraction=3) BigDecimal waterStart) {}

    public record View(String status, long revision, List<String> actions, LocalDate effectiveOn,
                       Instant respondBy, Instant warningAt, String complaintId, String winner, String refundPaymentId,
                       boolean needsElectricityStart, boolean needsWaterStart, String winnerChoice, Instant handoverAt,
                       Instant winnerChoiceDueAt) {}

    private static Instant choiceDeadline(LeaseManagement m, DisputeCaseRepository cases) {
        if (m.getWinnerComplaintId()==null || m.getWinnerChoice()!=null) return null;
        return cases.findById(m.getWinnerComplaintId()).map(d -> d.getResolvedAt())
                .map(at -> at.plus(Duration.ofDays(7))).orElse(null);
    }

    /** Both the billing sweep and the next admin decision hold the same lease lock. */
    static void continueIfExpired(Contract c, DisputeCaseRepository cases, Instant now, TerminationNotificationWriter notices) {
        var m = c.managementState();
        Instant until = choiceDeadline(m, cases);
        if (until==null || now.isBefore(until) || c.getStatus()!=ContractStatus.ACTIVE) return;
        m.setWinnerChoice("CONTINUE_LEASE");
        m.setWinnerChoiceAt(until);
        m.record("CONTINUE_LEASE " + m.getWinnerComplaintId(), "SYSTEM", now);
        notices.both(c, LEASE_DECISION_CONTINUED);
    }

    @Transactional(readOnly=true)
    public View get(String id, String actor) {
        var c = contracts.findById(id).orElseThrow(this::denied);
        return view(c, actor);
    }

    private AppException denied() { return new AppException(ContractErrorCode.CONTRACT_FORBIDDEN); }

    static int nextPeriod(LocalDate start, LocalDate today) {
        int index = Math.max(0, (int)java.time.temporal.ChronoUnit.MONTHS.between(YearMonth.from(start), YearMonth.from(today)));
        return start.plusMonths(index).isAfter(today) ? index : index + 1;
    }

    private View view(Contract c, String actor) {
        boolean owner = actor.equals(c.getLandlordId());
        if ((!owner && !actor.equals(c.getTenantId())) || c.getParentContractId() != null || DepositAgreementService.isDeposit(c))
            throw denied();
        var m = c.managementState();
        Instant until = choiceDeadline(m, cases);
        boolean expired = until != null && !time.now().isBefore(until);
        var actions = new ArrayList<String>();
        boolean paused = m.paused(time.today());
        boolean resumeScheduled = m.getResumeFrom()!=null && time.today().isBefore(m.getResumeFrom());
        boolean scheduled = m.getPauseFrom()!=null && time.today().isBefore(m.getPauseFrom());
        boolean pending = m.getManagementRequest()!=null;
        String status = paused ? m.getPauseMode() : (pending || scheduled ? "STOP_REQUESTED" : "MANAGED");
        LocalDate effective = resumeScheduled ? m.getResumeFrom() : (scheduled || paused ? m.getPauseFrom() : null);
        if (c.getStatus() == ContractStatus.ACTIVE) {
            var r = rentals.findById(c.getRentalRequestId()).orElseThrow(this::denied);
            var start = r.getMoveInDate();
            int next = nextPeriod(start, time.today());
            if (!scheduled && !resumeScheduled && c.getAgreedEarlyEndExclusive()==null) {
                if (pending) {
                    if (actor.equals(m.getManagementRequester())) actions.add("WITHDRAW_" + m.getManagementRequest());
                    else {
                        if (next < ContractLeaseCalc.months(c,r)) actions.add("APPROVE_" + m.getManagementRequest());
                        actions.add("DECLINE_" + m.getManagementRequest());
                    }
                    effective = start.plusMonths(next);
                } else if (next < ContractLeaseCalc.months(c,r)) actions.add(paused ? "REQUEST_RESUME" : "REQUEST_STOP");
                if (m.getInactivityWarningAt()!=null) actions.add("KEEP_ACTIVE");
            }
            if (!expired && m.getWinnerChoice()==null && (owner ? "LANDLORD" : "TENANT").equals(m.getLeaseWinner())) {
                actions.add("CONTINUE_LEASE");
                actions.add("TERMINATE");
            }
        } else if (owner && c.getStatus()==ContractStatus.TERMINATED && "TERMINATE".equals(m.getWinnerChoice())
                && m.getDecisionHandoverAt()==null) actions.add("HANDOVER");
        boolean meters = owner && (actions.contains("APPROVE_RESUME") || actions.contains("REQUEST_RESUME"));
        return new View(status, m.revision(), actions, effective, m.getManagementRespondBy(), m.getInactivityWarningAt(),
                m.getWinnerComplaintId(), m.getLeaseWinner(), m.getDecisionRefundId(),
                meters && lifecycle.metered(c,"PER_KWH"), meters && lifecycle.metered(c,"PER_M3"),
                expired ? "CONTINUE_LEASE" : m.getWinnerChoice(), m.getDecisionHandoverAt(), expired ? null : until);
    }

    @Transactional
    public View act(String id, String actor, String action, Change change) {
        var c = contracts.findByIdForUpdate(id).orElseThrow(this::denied);
        var before = view(c, actor);
        var m = c.managementState();
        if (change.revision()==null || change.revision()!=m.revision())
            throw new AppException(ContractErrorCode.LIFECYCLE_INVALID, "Hồ sơ vừa thay đổi. Vui lòng tải lại.");
        if (!before.actions().contains(action)) throw denied();
        if (m.getResumeFrom()!=null && !m.getResumeFrom().isAfter(time.today())) m.archivePause();
        if ("REQUEST_RESUME".equals(action) || "APPROVE_RESUME".equals(action)) {
            if (before.needsElectricityStart() && change.electricityStart()==null
                    || before.needsWaterStart() && change.waterStart()==null)
                throw new AppException(ContractErrorCode.LIFECYCLE_INVALID, "Cần chỉ số đầu kỳ khi bật lại.");
            if (actor.equals(c.getLandlordId())) {
                m.setRestartElectricity(change.electricityStart());
                m.setRestartWater(change.waterStart());
            }
        }
        switch (action) {
            case "REQUEST_STOP", "REQUEST_RESUME" -> {
                m.setManagementRequester(actor);
                m.setManagementRequest(action.substring("REQUEST_".length()));
                m.setManagementRespondBy(time.now().plus(Duration.ofHours(48)));
            }
            case "APPROVE_STOP", "APPROVE_RESUME" -> {
                var start = rentals.findById(c.getRentalRequestId()).orElseThrow(this::denied).getMoveInDate();
                int next = nextPeriod(start, time.today());
                if ("APPROVE_STOP".equals(action)) {
                    m.setPauseMode("EXTERNAL_MANAGEMENT");
                    m.setPauseIndex(next);
                    m.setPauseFrom(start.plusMonths(next));
                } else {
                    m.setResumeIndex(next);
                    m.setResumeFrom(start.plusMonths(next));
                }
                m.clearRequest();
            }
            case "DECLINE_STOP", "WITHDRAW_STOP", "DECLINE_RESUME", "WITHDRAW_RESUME" -> m.clearRequest();
            case "KEEP_ACTIVE" -> { /* Explicit activity resets the two-period clock below. */ }
            case "CONTINUE_LEASE", "TERMINATE" -> {
                if (change.complaintId()==null || !change.complaintId().equals(m.getWinnerComplaintId())) throw denied();
                if ("TERMINATE".equals(action)) {
                    lifecycle.terminateByDecision(c, m);
                    m.clearRequest();
                }
                m.setWinnerChoice(action);
                m.setWinnerChoiceAt(time.now());
            }
            case "HANDOVER" -> {
                lifecycle.handoverByDecision(c);
                m.setDecisionHandoverAt(time.now());
            }
            default -> throw denied();
        }
        m.setManagementActivityAt(time.now());
        m.setInactivityWarningAt(null);
        m.record(action, actor, time.now());
        c.setManagement(m);
        if (action.startsWith("REQUEST_")) notices.other(c, actor, LEASE_MANAGEMENT_REQUEST);
        else if (!"HANDOVER".equals(action) && !"TERMINATE".equals(action)) notices.both(c, LEASE_MANAGEMENT_UPDATED);
        return view(c, actor);
    }
}
