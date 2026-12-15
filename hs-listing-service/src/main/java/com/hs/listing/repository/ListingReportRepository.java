package com.hs.listing.repository;

import com.hs.listing.model.ListingReport;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;

import java.util.Optional;

public interface ListingReportRepository extends JpaRepository<ListingReport, String> {
    boolean existsByListingIdAndReporterIdAndDecisionIsNull(String listingId, String reporterId);

    @EntityGraph(attributePaths = "listing")
    Page<ListingReport> findByDecisionIsNull(Pageable pageable);

    @EntityGraph(attributePaths = "listing")
    Page<ListingReport> findByDecisionIsNotNull(Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ListingReport r where r.id = :id")
    Optional<ListingReport> findForDecision(@org.springframework.data.repository.query.Param("id") String id);
}
