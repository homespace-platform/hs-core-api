package com.hs.listing.service;

import com.hs.common.advice.entity.AppException;
import com.hs.listing.model.Listing;
import com.hs.listing.model.ListingReport;
import com.hs.listing.model.ListingReport.Decision;
import com.hs.listing.model.constant.ListingStatus;
import com.hs.listing.repository.ListingReportRepository;
import com.hs.listing.repository.ListingRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListingReportServiceTest {
    private final ListingRepository listings = mock(ListingRepository.class);
    private final ListingReportRepository reports = mock(ListingReportRepository.class);
    private final ListingStatusService statuses = mock(ListingStatusService.class);
    private final ListingReportService service = new ListingReportService(listings, reports, statuses);
    private final Listing listing = Listing.builder().id("l").ownerId("owner").status(ListingStatus.PUBLISHED).build();
    private final ListingReport report = new ListingReport(listing, "visitor", "private text");

    ListingReportServiceTest() {
        when(listings.findByIdForUpdate("l")).thenReturn(Optional.of(listing));
        when(reports.findForDecision("r")).thenReturn(Optional.of(report));
    }

    @Test void submitOnlyQueuesAndDuplicateIsRejected() {
        service.submit("l", "visitor", " private text ");
        when(reports.existsByListingIdAndReporterIdAndDecisionIsNull("l", "visitor")).thenReturn(true);
        assertThrows(AppException.class, () -> service.submit("l", "visitor", "again"));
        verify(reports).save(argThat(r -> "private text".equals(r.getReason()) && r.getDecision() == null));
        verifyNoInteractions(statuses);
    }

    @Test void deniesAnonymousSelfAndPrivateListings() {
        assertThrows(AppException.class, () -> service.submit("l", null, "text"));
        assertThrows(AppException.class, () -> service.submit("l", "owner", "text"));
        listing.setStatus(ListingStatus.HIDDEN);
        assertThrows(AppException.class, () -> service.submit("l", "visitor", "text"));
        listing.setStatus(ListingStatus.PUBLISHED);
        listing.setPendingEditId("edit");
        assertThrows(AppException.class, () -> service.submit("l", "visitor", "text"));
        verifyNoInteractions(reports, statuses);
    }

    @Test void dismissIsFinalAndLeavesListingUntouched() {
        service.decide("r", "admin", Decision.DISMISS, "ok");
        assertEquals("admin", report.getDecidedBy());
        assertNotNull(report.getDecidedAt());
        assertThrows(AppException.class, () -> service.decide("r", "other", Decision.VIOLATION, "lock"));
        verifyNoInteractions(statuses);
    }

    @Test void violationUsesExistingModerationAndOnlyAdminReason() {
        service.decide("r", "admin", Decision.VIOLATION, " misleading price ");
        verify(statuses).changeByAdmin("admin", "l", ListingStatus.VIOLATION, "misleading price");
        assertEquals(Decision.VIOLATION, report.getDecision());
    }

    @Test void adminOwnerMayDismissAnotherPersonsReport() {
        assertNull(ListingReportService.ReportView.from(report, "owner").decisionBlockedReason());
        service.decide("r", "owner", Decision.DISMISS, "reviewed");
        assertEquals("owner", report.getDecidedBy());
        assertEquals(Decision.DISMISS, report.getDecision());
        verifyNoInteractions(statuses);
    }

    @Test void reporterCannotDecideAndProtectedRentalsCannotBeLocked() {
        String reason = ListingReportService.ReportView.from(report, "visitor").decisionBlockedReason();
        assertTrue(reason.contains("đã gửi"));
        for (var decision : Decision.values()) {
            var error = assertThrows(AppException.class, () -> service.decide("r", "visitor", decision, "test"));
            assertEquals(403, error.getStatusCode().value());
            assertEquals(reason, error.getMessage());
        }
        listing.setStatus(ListingStatus.RESERVED);
        assertThrows(AppException.class, () -> service.decide("r", "admin", Decision.VIOLATION, "lock"));
        listing.setStatus(ListingStatus.PUBLISHED);
        when(statuses.hasProtectedRental(listing)).thenReturn(true);
        assertThrows(AppException.class, () -> service.decide("r", "owner", Decision.VIOLATION, "lock"));
        verify(statuses, never()).changeByAdmin(any(), any(), any(), any());
        assertNull(report.getDecision());
    }
}
