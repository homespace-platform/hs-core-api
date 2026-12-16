package com.hs.listing.service;

import com.hs.common.advice.entity.AppException;
import com.hs.common.advice.entity.enums.ErrorCode;
import com.hs.common.dto.PageResponse;
import com.hs.listing.advice.ListingErrorCode;
import com.hs.listing.model.Listing;
import com.hs.listing.model.ListingReport;
import com.hs.listing.model.ListingReport.Decision;
import com.hs.listing.model.constant.ListingStatus;
import com.hs.listing.repository.ListingReportRepository;
import com.hs.listing.repository.ListingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Service
@RequiredArgsConstructor
public class ListingReportService {
    private final ListingRepository listings;
    private final ListingReportRepository reports;
    private final ListingStatusService statuses;

    @Transactional
    public void submit(String listingId, String reporterId, String reason) {
        requireActor(reporterId);
        // The listing lock serializes concurrent submissions, including double taps.
        Listing listing = listings.findByIdForUpdate(listingId)
                .orElseThrow(() -> new AppException(ListingErrorCode.LISTING_NOT_FOUND));
        if (reporterId.equals(listing.getOwnerId()))
            throw new AppException(ListingErrorCode.LISTING_FORBIDDEN, "Bạn không thể báo cáo tin của mình.");
        if (!listing.visibleToVisitors())
            throw new AppException(ListingErrorCode.LISTING_NOT_FOUND);
        if (reports.existsByListingIdAndReporterIdAndDecisionIsNull(listingId, reporterId))
            throw new AppException(ListingErrorCode.REPORT_PENDING);
        reports.save(new ListingReport(listing, reporterId, reason.strip()));
    }

    private static String decisionBlock(String adminId, Listing listing, ListingReport report) {
        if (adminId.equals(listing.getOwnerId()))
            return "Bạn là chủ tin đăng này. Vui lòng nhờ quản trị viên khác xử lý báo cáo.";
        if (adminId.equals(report.getReporterId()))
            return "Bạn đã gửi báo cáo này. Vui lòng nhờ quản trị viên khác xử lý.";
        return null;
    }

    public record ReportView(String id, String listingId, String title, ListingStatus status,
                             String reason, Instant reportedAt, Decision decision, String decisionNote, Instant decidedAt,
                             String decisionBlockedReason) {
        static ReportView from(ListingReport report, String adminId) {
            var listing = report.getListing();
            return new ReportView(report.getId(), listing.getId(), listing.getTitle(), listing.getStatus(),
                    report.getReason(), report.getReportedAt(), report.getDecision(), report.getDecisionNote(), report.getDecidedAt(),
                    report.getDecision() == null ? decisionBlock(adminId, listing, report) : null);
        }
    }

    @Transactional(readOnly = true)
    public PageResponse<ReportView> list(String adminId, boolean resolved, int page, int size) {
        requireActor(adminId);
        var request = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC,
                resolved ? "decidedAt" : "reportedAt", "id"));
        var result = resolved ? reports.findByDecisionIsNotNull(request) : reports.findByDecisionIsNull(request);
        return new PageResponse<>(result.map(report -> ReportView.from(report, adminId)));
    }

    @Transactional
    public void decide(String id, String adminId, Decision decision, String note) {
        requireActor(adminId);
        var report = reports.findForDecision(id).orElseThrow(() -> new AppException(ErrorCode.ROUTE_NOT_FOUND));
        if (report.getDecision() != null) throw new AppException(ListingErrorCode.REPORT_DECIDED);
        var listing = listings.findByIdForUpdate(report.getListing().getId())
                .orElseThrow(() -> new AppException(ListingErrorCode.LISTING_NOT_FOUND));
        String blocked = decisionBlock(adminId, listing, report);
        if (blocked != null) throw new AppException(ListingErrorCode.LISTING_FORBIDDEN, blocked);
        if (decision == Decision.VIOLATION) {
            if (listing.getStatus() != ListingStatus.PUBLISHED || listing.getPendingEditId() != null
                    || statuses.hasProtectedRental(listing))
                throw new AppException(ListingErrorCode.INVALID_LISTING_STATUS_TRANSITION,
                        "Tin đã đổi trạng thái hoặc có giao dịch thuê. Hãy kiểm tra lại trước khi xử lý.");
            // Only the moderator's own explanation may appear in listing history and notifications.
            statuses.changeByAdmin(adminId, listing.getId(), ListingStatus.VIOLATION, note.strip());
        }
        report.decide(decision, note.strip(), adminId);
    }

    private static void requireActor(String id) {
        if (id == null || id.isBlank()) throw new AppException(ErrorCode.UNAUTHENTICATED);
    }
}
