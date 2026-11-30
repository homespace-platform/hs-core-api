package com.hs.listing.service;

import com.hs.common.advice.entity.AppException;
import com.hs.listing.advice.ListingErrorCode;
import com.hs.listing.dto.request.CreatePriceNegotiationRequest;
import com.hs.listing.dto.request.RejectPriceNegotiationRequest;
import com.hs.listing.model.Listing;
import com.hs.listing.model.PriceNegotiation;
import com.hs.listing.model.constant.ListingStatus;
import com.hs.listing.model.constant.PriceNegotiationStatus;
import com.hs.listing.notification.PriceNegotiationNotificationWriter;
import com.hs.listing.notification.PriceNegotiationNotificationWriter.Event;
import com.hs.listing.notification.PriceNegotiationNotificationWriter.Side;
import com.hs.listing.repository.ListingRepository;
import com.hs.listing.repository.ListingStatusHistoryRepository;
import com.hs.listing.repository.PriceNegotiationRepository;
import com.hs.listing.model.ListingMedia;
import com.hs.listing.model.constant.ListingEnums.MediaType;
import com.hs.storage.config.StorageProperties;
import com.hs.storage.model.StorageObject;
import com.hs.storage.model.constant.StorageVisibility;
import com.hs.user.model.User;
import com.hs.user.repository.KycVerificationRepository;
import com.hs.user.repository.UserRepository;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PriceNegotiationServiceTest {
    PriceNegotiationRepository repo = mock(PriceNegotiationRepository.class);
    ListingRepository listings = mock(ListingRepository.class);
    ListingStatusHistoryRepository history = mock(ListingStatusHistoryRepository.class);
    UserRepository users = mock(UserRepository.class);
    PriceNegotiationNotificationWriter notes = mock(PriceNegotiationNotificationWriter.class);
    KycVerificationRepository kyc = mock(KycVerificationRepository.class);
    StorageProperties storage = new StorageProperties("b", "ap-southeast-1", Duration.ofMinutes(5), Duration.ofMinutes(5), null, null);
    PriceNegotiationService service = new PriceNegotiationService(repo, listings, history, users, notes, kyc, storage);
    Listing listing;

    @BeforeEach
    void setup() {
        listing = Listing.builder().id("l1").slug("phong-a-ab12cd34").ownerId("owner").title("Phòng A").status(ListingStatus.PUBLISHED)
                .negotiable(true).priceAmount(new BigDecimal("5000000.00")).build();
        when(listings.findByIdForUpdate("l1")).thenReturn(Optional.of(listing));
        when(repo.save(any(PriceNegotiation.class))).thenAnswer(c -> c.getArgument(0));
    }

    private void createFails(String amount, int code) {
        var e = assertThrows(AppException.class,
                () -> service.create("renter", new CreatePriceNegotiationRequest("l1", new BigDecimal(amount), null)));
        assertEquals(code, e.getCode());
    }

    @Test void createAcceptsBoundsInclusiveLowerExclusiveUpper() {
        var ok = service.create("renter", new CreatePriceNegotiationRequest("l1", new BigDecimal("3500000"), " hi "));
        assertEquals(PriceNegotiationStatus.PENDING, ok.status());
        assertEquals("hi", ok.message());
        assertEquals(0, new BigDecimal("5000000").compareTo(ok.listingPriceAtRequest()));
        verify(notes).enqueue(any(), eq(Event.PRICE_NEGOTIATION_SUBMITTED), eq(Side.OWNER));
        assertNotNull(service.create("renter", new CreatePriceNegotiationRequest("l1", new BigDecimal("4999999"), null)));
    }

    @Test void createRejectsOutOfRangeAndFractionalPrices() {
        int bad = ListingErrorCode.PRICE_NEGOTIATION_AMOUNT_INVALID.getCode();
        createFails("3499999", bad);
        createFails("5000000", bad);
        createFails("6000000", bad);
        createFails("4000000.5", bad);
        verify(repo, never()).save(any());
    }

    @Test void createRejectsDuplicatePendingOwnListingNotNegotiableNotPublishedAndPendingEdit() {
        when(repo.existsByListingIdAndRenterIdAndStatus("l1", "renter", PriceNegotiationStatus.PENDING)).thenReturn(true);
        createFails("4000000", ListingErrorCode.PRICE_NEGOTIATION_ALREADY_EXISTS.getCode());
        when(repo.existsByListingIdAndRenterIdAndStatus(any(), any(), any())).thenReturn(false);
        var own = assertThrows(AppException.class,
                () -> service.create("owner", new CreatePriceNegotiationRequest("l1", new BigDecimal("4000000"), null)));
        assertEquals(ListingErrorCode.CANNOT_RENT_OWN_LISTING.getCode(), own.getCode());
        listing.setNegotiable(false);
        createFails("4000000", ListingErrorCode.PRICE_NEGOTIATION_NOT_ALLOWED.getCode());
        listing.setNegotiable(true);
        listing.setPendingEditId("edit");
        createFails("4000000", ListingErrorCode.LISTING_NOT_AVAILABLE_FOR_RENT.getCode());
        listing.setPendingEditId(null);
        listing.setStatus(ListingStatus.HIDDEN);
        createFails("4000000", ListingErrorCode.LISTING_NOT_AVAILABLE_FOR_RENT.getCode());
    }

    private PriceNegotiation pending(String id, String amount) {
        return PriceNegotiation.builder().id(id).listing(listing).ownerId("owner").renterId("r-" + id)
                .proposedAmount(new BigDecimal(amount)).listingPriceAtRequest(new BigDecimal("5000000"))
                .status(PriceNegotiationStatus.PENDING).respondBy(Instant.now().plusSeconds(3600)).build();
    }

    private PriceNegotiation arrangeAccept(PriceNegotiation n, List<PriceNegotiation> others) {
        when(repo.findListingIdByNegotiationId(n.getId())).thenReturn(Optional.of("l1"));
        when(repo.findByIdForUpdate(n.getId())).thenReturn(Optional.of(n));
        when(repo.findPendingForUpdate("l1", n.getId(), PriceNegotiationStatus.PENDING)).thenReturn(others);
        when(repo.rejectCompetingPending(eq("l1"), eq(n.getId()), any(), any(), any(), any(), eq("owner"))).thenReturn(others.size());
        return n;
    }

    @Test void acceptLowersOnlyPriceRejectsOthersAndNotifies() {
        var n = arrangeAccept(pending("n1", "4000000"), List.of(pending("n2", "4500000")));
        listing.setDepositAmount(new BigDecimal("1"));
        var res = service.accept("owner", "n1");
        assertEquals(PriceNegotiationStatus.ACCEPTED, res.status());
        assertEquals(0, new BigDecimal("4000000").compareTo(listing.getPriceAmount()));
        assertEquals(new BigDecimal("1"), listing.getDepositAmount());
        verify(repo).rejectCompetingPending(eq("l1"), eq("n1"), eq(PriceNegotiationStatus.PENDING),
                eq(PriceNegotiationStatus.AUTO_REJECTED), eq("Chủ nhà đã chấp thuận mức giá khác cho tin đăng này."), any(), eq("owner"));
        verify(history).save(any());
        verify(notes).enqueue(n, Event.PRICE_NEGOTIATION_ACCEPTED, Side.RENTER);
        verify(notes).enqueue(any(), eq(Event.PRICE_NEGOTIATION_AUTO_REJECTED), eq(Side.RENTER));
    }

    @Test void acceptFailsOnStalePriceExpiredWrongOwnerAndClosedListing() {
        var stale = arrangeAccept(pending("n1", "4000000"), List.of());
        listing.setPriceAmount(new BigDecimal("3900000"));
        var e = assertThrows(AppException.class, () -> service.accept("owner", "n1"));
        assertEquals(ListingErrorCode.PRICE_NEGOTIATION_PRICE_CHANGED.getCode(), e.getCode());
        assertEquals(409, e.getStatusCode().value());
        assertEquals(0, new BigDecimal("3900000").compareTo(listing.getPriceAmount()));

        listing.setPriceAmount(new BigDecimal("5000000"));
        stale.setRespondBy(Instant.now().minusSeconds(1));
        assertEquals(ListingErrorCode.INVALID_PRICE_NEGOTIATION_STATUS.getCode(),
                assertThrows(AppException.class, () -> service.accept("owner", "n1")).getCode());
        stale.setRespondBy(Instant.now().plusSeconds(60));
        assertEquals(ListingErrorCode.PRICE_NEGOTIATION_FORBIDDEN.getCode(),
                assertThrows(AppException.class, () -> service.accept("intruder", "n1")).getCode());
        listing.setPendingEditId("edit");
        assertEquals(ListingErrorCode.PRICE_NEGOTIATION_NOT_ALLOWED.getCode(),
                assertThrows(AppException.class, () -> service.accept("owner", "n1")).getCode());
        verify(repo, never()).rejectCompetingPending(any(), any(), any(), any(), any(), any(), any());
    }

    @Test void rejectAndCancel() {
        var n = pending("n1", "4000000");
        when(repo.findByIdForUpdate("n1")).thenReturn(Optional.of(n));
        var res = service.reject("owner", "n1", new RejectPriceNegotiationRequest(" Giá thấp "));
        assertEquals(PriceNegotiationStatus.REJECTED, res.status());
        assertEquals("Giá thấp", res.rejectReason());
        verify(notes).enqueue(n, Event.PRICE_NEGOTIATION_REJECTED, Side.RENTER);
        assertEquals(ListingErrorCode.INVALID_PRICE_NEGOTIATION_STATUS.getCode(),
                assertThrows(AppException.class, () -> service.cancel("r-n1", "n1")).getCode());

        var m = pending("n2", "4000000");
        when(repo.findByIdForUpdate("n2")).thenReturn(Optional.of(m));
        assertEquals(ListingErrorCode.PRICE_NEGOTIATION_FORBIDDEN.getCode(),
                assertThrows(AppException.class, () -> service.cancel("other", "n2")).getCode());
        assertEquals(PriceNegotiationStatus.CANCELLED_BY_RENTER, service.cancel("r-n2", "n2").status());
    }

    @Test void expiryJobExpiresOnlyOverdueRowsAndNotifiesBoth() {
        var due = pending("n1", "4000000");
        due.setRespondBy(Instant.now().minusSeconds(5));
        var notDue = pending("n2", "4000000"); // locked re-check sees it is not overdue
        when(repo.findByStatusAndRespondByLessThanEqual(eq(PriceNegotiationStatus.PENDING), any())).thenReturn(List.of(due, notDue));
        when(repo.findByIdForUpdate("n1")).thenReturn(Optional.of(due));
        when(repo.findByIdForUpdate("n2")).thenReturn(Optional.of(notDue));
        assertEquals(1, service.expirePending(Instant.now()));
        assertEquals(PriceNegotiationStatus.EXPIRED, due.getStatus());
        assertEquals(PriceNegotiationStatus.PENDING, notDue.getStatus());
        verify(notes).enqueueBoth(due, Event.PRICE_NEGOTIATION_EXPIRED);
    }

    @Test void listingLeavingPublishedExpiresItsPendingProposals() {
        var n = pending("n1", "4000000");
        when(repo.findPendingForUpdate("l1", "", PriceNegotiationStatus.PENDING)).thenReturn(List.of(n));
        assertEquals(1, service.expirePendingForListing("l1", "Tin đăng đã bị quản trị viên khóa"));
        assertEquals(PriceNegotiationStatus.EXPIRED, n.getStatus());
        assertEquals("Tin đăng đã bị quản trị viên khóa", n.getRejectReason());
        verify(notes).enqueue(n, Event.PRICE_NEGOTIATION_EXPIRED, Side.RENTER);
        verify(notes, never()).enqueue(n, Event.PRICE_NEGOTIATION_EXPIRED, Side.OWNER);
    }

    @Test void requireNoPendingBlocksOnlyWhenAProposalWaits() {
        when(repo.countActiveByListingIdAndStatus("l1", PriceNegotiationStatus.PENDING)).thenReturn(0L);
        service.requireNoPending("l1");
        when(repo.countActiveByListingIdAndStatus("l1", PriceNegotiationStatus.PENDING)).thenReturn(2L);
        var ex = assertThrows(AppException.class, () -> service.requireNoPending("l1"));
        assertEquals(ListingErrorCode.PRICE_NEGOTIATION_PENDING.getCode(), ex.getCode());
    }

    private ListingMedia image(Listing l, String key, int sort, boolean cover, StorageVisibility visibility) {
        var m = new ListingMedia();
        m.setListing(l);
        m.setMediaType(MediaType.IMAGE);
        m.setSortOrder(sort);
        m.setCover(cover);
        m.setStorageObject(StorageObject.builder().bucketName("b").objectKey(key).visibility(visibility).build());
        return m;
    }

    @SuppressWarnings("unchecked")
    @Test void ownerPageAddsSlugThumbnailAvatarAndVerifiedInBatch() {
        var bare = Listing.builder().id("l2").title("Phòng B").priceAmount(new BigDecimal("4000000")).build();
        var a = pending("n1", "4000000");
        var b = pending("n2", "4000000");
        b.setListing(bare);
        var renter = new User();
        renter.setId("r-n1");
        renter.setFirstName("An");
        renter.setAvatarUrl("https://cdn/a.png");
        when(repo.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(a, b)));
        when(users.findAllById(any())).thenReturn(List.of(renter));
        when(kyc.findUserIdsByProviderInAndStatus(any(), any(), any())).thenReturn(List.of("r-n1"));
        when(listings.findImagesByListingIds(any())).thenReturn(List.of(
                image(listing, "second.jpg", 2, false, StorageVisibility.PUBLIC),
                image(listing, "private-cover.jpg", 0, true, StorageVisibility.PRIVATE),
                image(listing, "first.jpg", 1, false, StorageVisibility.PUBLIC)));

        var items = service.getOwner("owner", null, "PENDING", 1, 10).getResult();

        var first = items.get(0);
        assertEquals("phong-a-ab12cd34", first.listingSlug());
        assertEquals("https://b.s3.ap-southeast-1.amazonaws.com/first.jpg", first.listingThumbnailUrl());
        assertEquals("https://cdn/a.png", first.renterAvatarUrl());
        assertEquals("An", first.renterName());
        assertTrue(first.renterVerified());
        var second = items.get(1);
        assertNull(second.listingSlug());
        assertNull(second.listingThumbnailUrl());
        assertNull(second.renterAvatarUrl());
        assertFalse(second.renterVerified());
        verify(users, times(1)).findAllById(any());
        verify(kyc, times(1)).findUserIdsByProviderInAndStatus(any(), any(), any());
        verify(listings, times(1)).findImagesByListingIds(any());
    }

    @Test void statusFilterAcceptsOneOrManyAndRejectsUnknown() {
        assertNull(PriceNegotiationService.parseStatuses(null));
        assertNull(PriceNegotiationService.parseStatuses(" "));
        assertEquals(EnumSet.of(PriceNegotiationStatus.PENDING), PriceNegotiationService.parseStatuses("PENDING"));
        assertEquals(EnumSet.of(PriceNegotiationStatus.REJECTED, PriceNegotiationStatus.AUTO_REJECTED),
                PriceNegotiationService.parseStatuses("REJECTED, AUTO_REJECTED"));
        var e = assertThrows(AppException.class, () -> service.getOwner("owner", null, "REJECTED,BOGUS", 1, 10));
        assertEquals(400, e.getStatusCode().value());
        assertEquals("Trạng thái đề xuất giá không hợp lệ. Giá trị hợp lệ: PENDING, ACCEPTED, REJECTED, AUTO_REJECTED, "
                + "CANCELLED_BY_RENTER, EXPIRED.", e.getMessage());
        assertFalse(e.getMessage().contains("BOGUS"));
        assertThrows(AppException.class, () -> service.getMine("renter", "<script>", 1, 10));
        verify(repo, never()).findAll(any(Specification.class), any(Pageable.class));
    }

    @Test void getByIdAllowsOwnerAndRenterOnlyAndHidesFromStrangers() {
        var n = pending("n1", "4000000");
        when(repo.findById("n1")).thenReturn(Optional.of(n));
        when(repo.findById("missing")).thenReturn(Optional.empty());
        assertEquals("n1", service.getById("owner", "n1").id());
        var own = service.getById("r-n1", "n1");
        assertEquals("phong-a-ab12cd34", own.listingSlug());
        int notFound = ListingErrorCode.PRICE_NEGOTIATION_NOT_FOUND.getCode();
        assertEquals(notFound, assertThrows(AppException.class, () -> service.getById("stranger", "n1")).getCode());
        assertEquals(notFound, assertThrows(AppException.class, () -> service.getById("owner", "missing")).getCode());
    }
}
