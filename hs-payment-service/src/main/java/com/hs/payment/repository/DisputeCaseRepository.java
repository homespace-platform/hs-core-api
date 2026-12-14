package com.hs.payment.repository;
import com.hs.payment.model.DisputeCase;
import com.hs.payment.model.DisputeCaseEvent;
import com.hs.payment.model.constant.DisputeCaseStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.*;
import java.util.*;
public interface DisputeCaseRepository extends JpaRepository<DisputeCase,String>, JpaSpecificationExecutor<DisputeCase> {
    List<DisputeCase> findByDisputedPaymentIdOrderByOpenedAtAsc(String paymentId);
    @Query("""
        select e from DisputeCaseEvent e
        where e.caseId in (select c.id from DisputeCase c where c.disputedPaymentId=:paymentId)
          and e.action in ('CLOSE','WITHDRAW','REOPEN')
        order by e.caseId, e.revision
        """)
    List<DisputeCaseEvent> paymentRoundTransitions(@Param("paymentId") String paymentId);

    // A party may close or reopen FOLLOW_UP. The original admin decision still binds that report.
    // Keep the closed-case check for decisions without a historical event.
    @Query("""
        select count(c) > 0 from DisputeCase c
        where c.disputedPaymentId=:paymentId and (
          exists (select e.id from DisputeCaseEvent e where e.caseId=c.id
            and e.actorRole='ADMIN' and e.action='DECIDE' and e.occurredAt>=:reportedAt)
          or (c.complaintStage='CLOSED' and c.resolvedAt>=:reportedAt
            and c.resolvedBy<>c.payerId and c.resolvedBy<>c.payeeId
            and c.complaintOutcome in ('LANDLORD_FAVORED','TENANT_FAVORED','RECORD_FINDING')))
        """)
    boolean hasAdminDecisionSince(@Param("paymentId") String paymentId, @Param("reportedAt") java.time.Instant reportedAt);
    Optional<DisputeCase> findByActiveKey(String activeKey);
    boolean existsByRentalRequestIdAndActiveKeyIsNotNull(String rentalRequestId);
    @Query("""
        select count(c) > 0 from DisputeCase c
        where c.activeKey is not null
        and (c.disputedPaymentId=:paymentId or (c.disputedPaymentId is null and c.rentalRequestId=:rentalId and
             (c.complaintCategory is null or c.complaintCategory not in ('CONDITION','REPAIR'))))
        """)
    boolean existsBlockingPayment(@Param("rentalId") String rentalId, @Param("paymentId") String paymentId);
    @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select c from DisputeCase c where c.id=:id")
    Optional<DisputeCase> findByIdForUpdate(@Param("id") String id);
    Page<DisputeCase> findByStatus(DisputeCaseStatus status,Pageable pageable);
    List<DisputeCase> findBySubjectTypeAndRentalRequestIdOrderByOpenedAtDesc(String subjectType,String rentalRequestId);
    List<DisputeCase> findBySubjectTypeAndRentalRequestIdOrderByOpenedAtDesc(String subjectType,String rentalRequestId,Pageable pageable);
    List<DisputeCase> findBySubjectTypeAndRentalRequestIdAndStatusNotOrderByOpenedAtDesc(String subjectType,String rentalRequestId,DisputeCaseStatus status);
}
