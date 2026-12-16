package com.hs.listing.service;

import com.hs.common.advice.entity.AppException;
import com.hs.listing.dto.ai.AiListingReviewDtos.ReviewRequest;
import com.hs.listing.dto.request.CreateListingRequest;
import com.hs.listing.dto.request.ListingChargeRequest;
import com.hs.listing.dto.response.ListingAddressResponse;
import com.hs.listing.dto.response.ListingDetailResponse;
import com.hs.listing.model.Listing;
import com.hs.listing.model.ListingAddress;
import com.hs.listing.model.constant.ListingCategory;
import com.hs.listing.model.constant.ListingEnums.BillingMethod;
import com.hs.listing.model.constant.ListingEnums.ChargeType;
import com.hs.listing.model.constant.ListingStatus;
import com.hs.listing.repository.ListingRepository;
import com.hs.user.repository.KycVerificationRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ListingAiReviewServiceTest {
    private static final Instant SUBMITTED = Instant.parse("2026-11-30T10:00:00Z");
    private final ListingRepository listings = mock(ListingRepository.class);
    private final ListingService content = mock(ListingService.class);
    private final ListingAdminService admin = mock(ListingAdminService.class);
    private final ListingQueryService query = mock(ListingQueryService.class);
    private final KycVerificationRepository kyc = mock(KycVerificationRepository.class);
    private final ListingAiReviewService service = new ListingAiReviewService(listings, content, admin, query, kyc,
            mock(PlatformTransactionManager.class));

    private static Listing pending(String id) {
        return Listing.builder().id(id).ownerId("owner").status(ListingStatus.PENDING_REVIEW).submittedAt(SUBMITTED).build();
    }

    private void lock(Listing listing) {
        when(listings.findByIdForUpdate(listing.getId())).thenReturn(Optional.of(listing));
    }

    @Test void queueReturnsUnreviewedNewAndEditItemsWithTheirReviewKeys() {
        var fresh = pending("new");
        var edited = pending("edit"); edited.setPendingEditId("edit-1");
        var reviewed = pending("done"); reviewed.setAiReviewKey("submit:" + SUBMITTED);
        when(listings.findAiReviewCandidates(eq(ListingStatus.PENDING_REVIEW), any())).thenReturn(List.of(fresh, edited, reviewed));
        var liveDetail = mock(ListingDetailResponse.class);
        when(liveDetail.title()).thenReturn("Căn hộ");
        when(liveDetail.category()).thenReturn(ListingCategory.APARTMENT);
        when(liveDetail.address()).thenReturn(new ListingAddressResponse(null, null, null, "hidden", null, null, null, null,
                null, null, null, null, "W1", null, null, null, null));
        when(liveDetail.charges()).thenReturn(List.of(
                new ListingChargeRequest(ChargeType.ELECTRICITY, BillingMethod.PER_KWH, new BigDecimal("3500"), "VND", null, false, null, null, 0),
                new ListingChargeRequest(ChargeType.OTHER, BillingMethod.PER_MONTH, new BigDecimal("50000"), "VND", null, false, "Rác", null, 1)));
        when(query.toDetail(fresh)).thenReturn(liveDetail);
        var edit = mock(CreateListingRequest.class);
        var proposed = Listing.builder().id("edit").build();
        var address = new ListingAddress();
        when(content.pendingEdit(edited)).thenReturn(edit);
        when(content.reviewContent(edited, edit)).thenReturn(new ListingService.ReviewContent(proposed, address));
        var editDetail = mock(ListingDetailResponse.class);
        when(editDetail.title()).thenReturn("Nội dung đã gửi");
        when(query.toDetail(proposed, ListingAddressResponse.from(address))).thenReturn(editDetail);
        when(kyc.existsByUserIdAndProviderInAndStatus(eq("owner"), any(), any())).thenReturn(true);

        var items = service.queue(500);

        assertEquals(2, items.size());
        var first = items.get(0);
        assertEquals("submit:" + SUBMITTED, first.reviewKey()); assertEquals("NEW", first.kind());
        assertEquals("Căn hộ", first.title()); assertEquals("APARTMENT", first.category()); assertEquals("W1", first.wardId());
        assertEquals(Boolean.TRUE, first.ownerVerified());
        assertEquals("PER_KWH", first.electricity().mode()); assertNull(first.water());
        assertEquals("Rác", first.customFees().get(0).name());
        assertEquals("edit-1", items.get(1).reviewKey()); assertEquals("EDIT", items.get(1).kind());
        assertEquals("Nội dung đã gửi", items.get(1).title());
        verify(listings).findAiReviewCandidates(any(), argThat(p -> p.getPageSize() == 50));
        verify(query, never()).toDetail(edited);
    }

    @Test void unreadableListingIsStampedManualAndLeavesTheQueueWhileLaterListingsStillCome() {
        var broken = pending("broken"); broken.setPendingEditId("edit-x"); lock(broken);
        var later = pending("later"); later.setSubmittedAt(SUBMITTED.plusSeconds(60));
        // Simulates the DB filter: unreviewed, or reviewed before the latest submission.
        when(listings.findAiReviewCandidates(eq(ListingStatus.PENDING_REVIEW), any())).thenAnswer(i ->
                java.util.stream.Stream.of(broken, later).filter(l -> l.getAiReviewedAt() == null
                        || (l.getSubmittedAt() != null && l.getAiReviewedAt().isBefore(l.getSubmittedAt()))).toList());
        when(content.pendingEdit(broken)).thenThrow(new AppException(409, "Không đọc được", HttpStatus.CONFLICT));
        var detail = mock(ListingDetailResponse.class);
        when(query.toDetail(later)).thenReturn(detail);

        var first = service.queue(10);
        assertEquals(List.of("later"), first.stream().map(i -> i.listingId()).toList());
        assertEquals("MANUAL", broken.getAiReviewVerdict()); assertEquals("edit-x", broken.getAiReviewKey());
        assertEquals("core", broken.getAiReviewModel());
        assertEquals("AI không đọc được nội dung tin, cần admin duyệt.", broken.getAiReviewReasons());
        verify(listings).save(broken);

        var second = service.queue(10);
        assertEquals(List.of("later"), second.stream().map(i -> i.listingId()).toList());
        verify(content, times(1)).pendingEdit(broken);
    }

    @Test void staleKeyOrNonPendingIsAConflictAndChangesNothing() {
        var listing = pending("l"); lock(listing);
        var stale = assertThrows(AppException.class, () ->
                service.review("l", new ReviewRequest("submit:old", "APPROVE", true, List.of(), null)));
        assertEquals(HttpStatus.CONFLICT, stale.getStatusCode());
        listing.setStatus(ListingStatus.PUBLISHED);
        var published = assertThrows(AppException.class, () ->
                service.review("l", new ReviewRequest("submit:" + SUBMITTED, "APPROVE", true, List.of(), null)));
        assertEquals(HttpStatus.CONFLICT, published.getStatusCode());
        assertNull(listing.getAiReviewKey());
        verify(listings, never()).save(any()); verifyNoInteractions(admin);
    }

    @Test void invalidInputIsBadRequest() {
        for (var bad : List.of(new ReviewRequest(" ", "MANUAL", false, null, null),
                new ReviewRequest("k", "BOGUS", false, null, null),
                new ReviewRequest("k", "REJECT", false, List.of(), null),
                new ReviewRequest("k", "MANUAL", null, null, null),
                new ReviewRequest("k", "MANUAL", false, java.util.Collections.nCopies(11, "x"), null),
                new ReviewRequest("k", "MANUAL", false, List.of("x".repeat(301)), null))) {
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(AppException.class, () -> service.review("l", bad)).getStatusCode());
        }
        verifyNoInteractions(listings, admin);
    }

    @Test void manualVerdictStoresReasonsWithoutPublishing() {
        var listing = pending("l"); lock(listing);
        var result = service.review("l", new ReviewRequest("submit:" + SUBMITTED, "MANUAL", true,
                List.of("Ảnh mờ", "Giá\nbất thường"), "gpt"));
        assertFalse(result.applied()); assertEquals("PENDING_REVIEW", result.status());
        assertEquals("MANUAL", listing.getAiReviewVerdict()); assertEquals("Ảnh mờ\nGiá bất thường", listing.getAiReviewReasons());
        assertEquals("gpt", listing.getAiReviewModel()); assertNotNull(listing.getAiReviewedAt());
        assertTrue(ListingAiReviewService.isCurrent(listing));
        assertEquals(List.of("Ảnh mờ", "Giá bất thường"), ListingAiReviewService.adminReview(listing).reasons());
        verify(listings).save(listing); verifyNoInteractions(admin);
    }

    @Test void violationCorrectionsFollowNormalAiDecisionsForTheCurrentEditOnly() {
        var listing = pending("l");
        listing.setReviewOperationalStatus(ListingStatus.VIOLATION);
        listing.setPendingEditId("edit");
        lock(listing);
        assertThrows(AppException.class, () -> service.review("l",
                new ReviewRequest("old-edit", "APPROVE", true, List.of(), null)));
        verifyNoInteractions(admin);
        assertTrue(service.review("l", new ReviewRequest("edit", "APPROVE", true, List.of(), null)).applied());
        verify(admin).decideEdit("SYSTEM", "l", "edit", true, "Tự động duyệt bởi AI");

        listing.setPendingEditId("next");
        assertTrue(service.review("l", new ReviewRequest("next", "REJECT", true, List.of("Ảnh mờ"), null)).applied());
        verify(admin).decideEdit(eq("SYSTEM"), eq("l"), eq("next"), eq(false), contains("Ảnh mờ"));
    }

    @Test void approveWithoutAutoApplyOnlyStores() {
        var listing = pending("l"); lock(listing);
        var result = service.review("l", new ReviewRequest("submit:" + SUBMITTED, "APPROVE", false, List.of(), null));
        assertFalse(result.applied()); assertEquals("APPROVE", listing.getAiReviewVerdict());
        assertEquals(ListingStatus.PENDING_REVIEW, listing.getStatus()); verifyNoInteractions(admin);
    }

    @Test void autoApproveOfANewListingUsesTheAdminPublishPath() {
        var listing = pending("l"); lock(listing);
        when(admin.changeStatus("SYSTEM", "l", ListingStatus.PUBLISHED, "Tự động duyệt bởi AI")).thenAnswer(i -> {
            listing.setStatus(ListingStatus.PUBLISHED); return null;
        });
        var result = service.review("l", new ReviewRequest("submit:" + SUBMITTED, "APPROVE", true, List.of("Ổn"), "m"));
        assertTrue(result.applied()); assertEquals("PUBLISHED", result.status());
        assertEquals("APPROVE", listing.getAiReviewVerdict());
        verify(admin).changeStatus("SYSTEM", "l", ListingStatus.PUBLISHED, "Tự động duyệt bởi AI");
        verify(admin, never()).decideEdit(any(), any(), any(), anyBoolean(), any());
    }

    @Test void autoApproveOfAPendingEditApprovesThatEdit() {
        var listing = pending("l"); listing.setPendingEditId("edit-1"); lock(listing);
        var result = service.review("l", new ReviewRequest("edit-1", "APPROVE", true, List.of(), null));
        assertTrue(result.applied());
        verify(admin).decideEdit("SYSTEM", "l", "edit-1", true, "Tự động duyệt bởi AI");
        verify(admin, never()).changeStatus(any(), any(), any(), any());
    }

    @Test void refusedApprovalKeepsTheListingPendingAsManual() {
        var listing = pending("l"); lock(listing);
        when(admin.changeStatus(any(), any(), any(), any()))
                .thenThrow(new AppException(409, "Hết thời hạn đăng", HttpStatus.CONFLICT));
        var result = service.review("l", new ReviewRequest("submit:" + SUBMITTED, "APPROVE", true, List.of("Ổn"), null));
        assertFalse(result.applied()); assertEquals("PENDING_REVIEW", result.status());
        assertEquals("MANUAL", listing.getAiReviewVerdict());
        assertTrue(listing.getAiReviewReasons().contains("Hết thời hạn đăng"));
        verify(listings).save(listing);
    }

    @Test void rejectOfANewListingUsesTheAdminRejectPathEvenWithoutAutoApply() {
        var listing = pending("l"); lock(listing);
        var result = service.review("l", new ReviewRequest("submit:" + SUBMITTED, "REJECT", false,
                List.of("Ảnh không liên quan", "Giá sai"), "m"));
        assertTrue(result.applied());
        assertEquals("REJECT", listing.getAiReviewVerdict()); assertEquals("submit:" + SUBMITTED, listing.getAiReviewKey());
        assertEquals("Ảnh không liên quan\nGiá sai", listing.getAiReviewReasons()); assertEquals("m", listing.getAiReviewModel());
        verify(admin).changeStatus("SYSTEM", "l", ListingStatus.REJECTED,
                "Tin bị từ chối tự động: Ảnh không liên quan; Giá sai");
        verify(admin, never()).decideEdit(any(), any(), any(), anyBoolean(), any());
    }

    @Test void rejectThroughTheRealAdminPathReleasesTheMembershipReservation() {
        var history = mock(com.hs.listing.repository.ListingStatusHistoryRepository.class);
        var status = new ListingStatusService(listings, history, mock(ViewingAppointmentService.class), 30);
        var memberships = mock(com.hs.listing.membership.MembershipService.class);
        var outbox = mock(com.hs.listing.notification.ListingNotificationOutboxRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(status, "memberships", memberships);
        org.springframework.test.util.ReflectionTestUtils.setField(status, "notifications",
                new com.hs.listing.notification.ListingNotificationWriter(outbox, "test.notifications"));
        org.springframework.test.util.ReflectionTestUtils.setField(status, "favorites",
                mock(com.hs.listing.repository.ListingFavoriteRepository.class));
        var realAdmin = new ListingAdminService(listings, history, query, status, content, null, null, null);
        var ai = new ListingAiReviewService(listings, content, realAdmin, query, kyc, mock(PlatformTransactionManager.class));
        var listing = pending("l"); listing.setPublicationReservation("FREE"); lock(listing);

        var result = ai.review("l", new ReviewRequest("submit:" + SUBMITTED, "REJECT", false, List.of("Lừa đảo"), null));

        assertTrue(result.applied()); assertEquals("REJECTED", result.status());
        verify(memberships).finish(listing, false);
        verify(memberships, never()).finish(listing, true);
        verify(history).save(argThat(h -> h.getToStatus() == ListingStatus.REJECTED
                && "Tin bị từ chối tự động: Lừa đảo".equals(h.getReason())));
        verify(outbox).save(any());
    }

    @Test void rejectOfAPendingEditRejectsThatEdit() {
        var listing = pending("l"); listing.setPendingEditId("edit-1"); lock(listing);
        var result = service.review("l", new ReviewRequest("edit-1", "REJECT", false, List.of("Sai địa chỉ"), null));
        assertTrue(result.applied()); assertEquals("REJECT", listing.getAiReviewVerdict());
        verify(admin).decideEdit("SYSTEM", "l", "edit-1", false, "Tin bị từ chối tự động: Sai địa chỉ");
        verify(admin, never()).changeStatus(any(), any(), any(), any());
    }

    @Test void rejectWithAStaleKeyIsAConflict() {
        var listing = pending("l"); lock(listing);
        var stale = assertThrows(AppException.class, () ->
                service.review("l", new ReviewRequest("submit:old", "REJECT", true, List.of("x"), null)));
        assertEquals(HttpStatus.CONFLICT, stale.getStatusCode());
        assertNull(listing.getAiReviewVerdict()); verifyNoInteractions(admin);
    }

    @Test void refusedRejectionKeepsTheListingPendingAsManual() {
        var listing = pending("l"); lock(listing);
        when(admin.changeStatus(any(), any(), any(), any()))
                .thenThrow(new AppException(409, "Đang có hợp đồng", HttpStatus.CONFLICT));
        var result = service.review("l", new ReviewRequest("submit:" + SUBMITTED, "REJECT", true, List.of("x"), null));
        assertFalse(result.applied()); assertEquals("PENDING_REVIEW", result.status());
        assertEquals("MANUAL", listing.getAiReviewVerdict());
        assertEquals("Không thể tự động từ chối: Đang có hợp đồng", listing.getAiReviewReasons());
    }

    @Test void rejectReasonIsCutToTheAdminReasonLimit() {
        var reasons = java.util.Collections.nCopies(10, "y".repeat(300));
        String reason = ListingAiReviewService.rejectReason(reasons);
        assertEquals(1000, reason.length());
        assertTrue(reason.startsWith("Tin bị từ chối tự động: yyy")); assertTrue(reason.endsWith("y…"));
        assertEquals("Tin bị từ chối tự động: a; b", ListingAiReviewService.rejectReason(List.of("a", "b")));
    }
}
