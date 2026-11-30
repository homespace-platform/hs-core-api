package com.hs.listing.repository;

import com.hs.listing.model.PriceNegotiation;
import com.hs.listing.model.constant.PriceNegotiationStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface PriceNegotiationRepository extends JpaRepository<PriceNegotiation, String>, JpaSpecificationExecutor<PriceNegotiation> {

    // Read only the FK before locking the parent listing, so the lock order is listing first, negotiation second.
    @Query("SELECT n.listing.id FROM PriceNegotiation n WHERE n.id = :id AND n.active = true")
    Optional<String> findListingIdByNegotiationId(@Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT n FROM PriceNegotiation n WHERE n.id = :id")
    Optional<PriceNegotiation> findByIdForUpdate(@Param("id") String id);

    @Query("SELECT COUNT(n) FROM PriceNegotiation n WHERE n.listing.id = :listingId AND n.status = :status AND n.active = true")
    long countActiveByListingIdAndStatus(@Param("listingId") String listingId, @Param("status") PriceNegotiationStatus status);

    boolean existsByListingIdAndRenterIdAndStatus(String listingId, String renterId, PriceNegotiationStatus status);

    Optional<PriceNegotiation> findFirstByListingIdAndRenterIdAndActiveTrueOrderByCreatedAtDesc(String listingId, String renterId);

    List<PriceNegotiation> findByStatusAndRespondByLessThanEqual(PriceNegotiationStatus status, Instant now);

    List<PriceNegotiation> findByListingIdAndStatus(String listingId, PriceNegotiationStatus status);

    /** Row-locked pending proposals of a listing except one, in a deterministic order. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT n FROM PriceNegotiation n
            WHERE n.listing.id = :listingId AND n.id <> :exceptId AND n.status = :pending AND n.active = true
            ORDER BY n.id
            """)
    List<PriceNegotiation> findPendingForUpdate(@Param("listingId") String listingId,
            @Param("exceptId") String exceptId, @Param("pending") PriceNegotiationStatus pending);

    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE PriceNegotiation n
            SET n.status = :rejected, n.rejectReason = :reason, n.updatedAt = :at, n.updatedBy = :actorId
            WHERE n.listing.id = :listingId AND n.id <> :acceptedId AND n.status = :pending AND n.active = true
            """)
    int rejectCompetingPending(@Param("listingId") String listingId, @Param("acceptedId") String acceptedId,
            @Param("pending") PriceNegotiationStatus pending, @Param("rejected") PriceNegotiationStatus rejected,
            @Param("reason") String reason, @Param("at") Instant at, @Param("actorId") String actorId);
}
