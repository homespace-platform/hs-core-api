package com.hs.payment.membership;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface MembershipSagaRepository extends JpaRepository<MembershipSaga, String> {
    @Modifying
    @Query(value = """
        insert into membership_payment_sagas
          (id, order_id, owner_id, provider, transaction_no, amount_vnd, payment_id,
           state, attempts, next_attempt_at, created_at, updated_at)
        values (:#{#s.id}, :#{#s.orderId}, :#{#s.ownerId}, :#{#s.provider}, :#{#s.transactionNo},
                :#{#s.amountVnd}, :#{#s.paymentId}, 'VERIFIED', 0, :#{#s.nextAttemptAt},
                :#{#s.createdAt}, :#{#s.updatedAt})
        on conflict (provider,transaction_no) do nothing
        """, nativeQuery = true)
    void start(@Param("s") MembershipSaga saga);

    Optional<MembershipSaga> findByProviderAndTransactionNo(String provider, String transactionNo);

    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query(value = """
        update membership_payment_sagas set notification_stored_at = current_timestamp
        where notification_event_id = :eventId and order_id = :orderId and owner_id = :recipientId
          and notification_stored_at is null
        """, nativeQuery = true)
    int acknowledgeNotification(@Param("eventId") String eventId, @Param("orderId") String orderId,
                                @Param("recipientId") String recipientId);

    boolean existsByOrderIdAndState(String orderId, MembershipSaga.State state);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from MembershipSaga s where s.id=:id")
    Optional<MembershipSaga> lockById(@Param("id") String id);

    List<MembershipSaga> findTop20ByNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(Instant now);
    List<MembershipSaga> findByStateOrderByUpdatedAtDesc(MembershipSaga.State state, Pageable page);
}
