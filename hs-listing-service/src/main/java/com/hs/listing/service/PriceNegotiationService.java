package com.hs.listing.service;

import com.hs.common.advice.entity.AppException;
import com.hs.common.advice.entity.enums.ErrorCode;
import com.hs.common.dto.PageResponse;
import com.hs.listing.advice.ListingErrorCode;
import com.hs.listing.dto.request.CreatePriceNegotiationRequest;
import com.hs.listing.dto.request.RejectPriceNegotiationRequest;
import com.hs.listing.dto.response.PriceNegotiationResponse;
import com.hs.listing.model.Listing;
import com.hs.listing.model.ListingMedia;
import com.hs.listing.model.ListingStatusHistory;
import com.hs.listing.model.PriceNegotiation;
import com.hs.listing.model.constant.ListingStatus;
import com.hs.listing.model.constant.ListingStatusActorType;
import com.hs.listing.model.constant.PriceNegotiationStatus;
import com.hs.listing.notification.PriceNegotiationNotificationWriter;
import com.hs.listing.notification.PriceNegotiationNotificationWriter.Event;
import com.hs.listing.notification.PriceNegotiationNotificationWriter.Side;
import com.hs.listing.repository.ListingRepository;
import com.hs.listing.repository.ListingStatusHistoryRepository;
import com.hs.listing.repository.PriceNegotiationRepository;
import com.hs.storage.config.StorageProperties;
import com.hs.storage.model.StorageObject;
import com.hs.storage.model.constant.StorageVisibility;
import com.hs.user.model.User;
import com.hs.user.model.constant.KycStatus;
import com.hs.user.repository.KycVerificationRepository;
import com.hs.user.repository.UserRepository;
import com.hs.user.service.kyc.KycPolicy;
import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Renter price proposals on negotiable listings. Lock order is always listing first, then negotiation. */
@Slf4j
@Service
public class PriceNegotiationService {

    static final String AUTO_REJECT_REASON = "Chủ nhà đã chấp thuận mức giá khác cho tin đăng này.";
    static final String INVALID_STATUS_MESSAGE = "Trạng thái đề xuất giá không hợp lệ. Giá trị hợp lệ: "
            + EnumSet.allOf(PriceNegotiationStatus.class).stream().map(Enum::name).collect(Collectors.joining(", ")) + ".";
    static final String LISTING_UNAVAILABLE_REASON = "Tin đăng không còn nhận thương lượng giá.";
    private static final BigDecimal TEN = BigDecimal.TEN;
    private static final BigDecimal SEVEN = BigDecimal.valueOf(7);

    private final PriceNegotiationRepository negotiations;
    private final ListingRepository listingRepository;
    private final ListingStatusHistoryRepository historyRepository;
    private final UserRepository userRepository;
    private final PriceNegotiationNotificationWriter notifications;
    private final KycVerificationRepository kycRepository;
    private final StorageProperties storageProperties;
    @Autowired(required = false) private PlatformTransactionManager transactionManager;
    @Autowired(required = false) private com.hs.common.time.BillingTime businessTime;
    @Value("${price-negotiation.expiration-hours:72}") private long expirationHours = 72;

    public PriceNegotiationService(PriceNegotiationRepository negotiations, ListingRepository listingRepository,
            ListingStatusHistoryRepository historyRepository, UserRepository userRepository,
            PriceNegotiationNotificationWriter notifications, KycVerificationRepository kycRepository,
            StorageProperties storageProperties) {
        this.negotiations = negotiations;
        this.listingRepository = listingRepository;
        this.historyRepository = historyRepository;
        this.userRepository = userRepository;
        this.notifications = notifications;
        this.kycRepository = kycRepository;
        this.storageProperties = storageProperties;
    }

    private Instant now() { return businessTime == null ? Instant.now() : businessTime.now(); }

    private static boolean open(Listing l) {
        return l.getStatus() == ListingStatus.PUBLISHED && l.isNegotiable() && l.getPendingEditId() == null;
    }

    @Transactional
    public PriceNegotiationResponse create(String renterId, CreatePriceNegotiationRequest req) {
        if (renterId == null || renterId.isBlank()) throw new AppException(ErrorCode.UNAUTHENTICATED);
        Listing listing = listingRepository.findByIdForUpdate(req.listingId())
                .orElseThrow(() -> new AppException(ListingErrorCode.LISTING_NOT_FOUND));
        if (listing.getStatus() != ListingStatus.PUBLISHED || listing.getPendingEditId() != null)
            throw new AppException(ListingErrorCode.LISTING_NOT_AVAILABLE_FOR_RENT,
                    "Tin đăng hiện không nhận thương lượng giá.");
        if (!listing.isNegotiable()) throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_NOT_ALLOWED);
        if (renterId.equals(listing.getOwnerId()))
            throw new AppException(ListingErrorCode.CANNOT_RENT_OWN_LISTING, "Bạn không thể thương lượng giá tin đăng của chính mình.");
        if (negotiations.existsByListingIdAndRenterIdAndStatus(listing.getId(), renterId, PriceNegotiationStatus.PENDING))
            throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_ALREADY_EXISTS);

        BigDecimal proposed = req.proposedAmount();
        BigDecimal current = listing.getPriceAmount();
        if (proposed.stripTrailingZeros().scale() > 0)
            throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_AMOUNT_INVALID, "Mức giá đề xuất phải là số tiền nguyên (đồng).");
        if (proposed.compareTo(current) >= 0)
            throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_AMOUNT_INVALID, "Mức giá đề xuất phải thấp hơn giá hiện tại của tin đăng.");
        // proposed >= 70% of current, as 10 * proposed >= 7 * current: exact, no rounding.
        if (proposed.multiply(TEN).compareTo(current.multiply(SEVEN)) < 0)
            throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_AMOUNT_INVALID, "Mức giá đề xuất không được thấp hơn 70% giá hiện tại của tin đăng.");

        PriceNegotiation saved = negotiations.save(PriceNegotiation.builder()
                .id(UUID.randomUUID().toString())
                .listing(listing)
                .ownerId(listing.getOwnerId())
                .renterId(renterId)
                .proposedAmount(proposed)
                .listingPriceAtRequest(current)
                .message(req.message() != null && !req.message().isBlank() ? req.message().trim() : null)
                .status(PriceNegotiationStatus.PENDING)
                .respondBy(now().plus(Duration.ofHours(expirationHours)))
                .build());
        notifications.enqueue(saved, Event.PRICE_NEGOTIATION_SUBMITTED, Side.OWNER);
        log.info("Renter [{}] proposed a price for listing [{}] (negotiation [{}])", renterId, listing.getId(), saved.getId());
        return toResponse(saved);
    }

    @Transactional
    public PriceNegotiationResponse accept(String ownerId, String negotiationId) {
        if (ownerId == null || ownerId.isBlank()) throw new AppException(ErrorCode.UNAUTHENTICATED);
        String listingId = negotiations.findListingIdByNegotiationId(negotiationId)
                .orElseThrow(() -> new AppException(ListingErrorCode.PRICE_NEGOTIATION_NOT_FOUND));
        Listing listing = listingRepository.findByIdForUpdate(listingId)
                .orElseThrow(() -> new AppException(ListingErrorCode.LISTING_NOT_FOUND));
        PriceNegotiation n = negotiations.findByIdForUpdate(negotiationId)
                .orElseThrow(() -> new AppException(ListingErrorCode.PRICE_NEGOTIATION_NOT_FOUND));
        if (!ownerId.equals(n.getOwnerId())) throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_FORBIDDEN);
        if (n.getStatus() != PriceNegotiationStatus.PENDING) throw new AppException(ListingErrorCode.INVALID_PRICE_NEGOTIATION_STATUS);
        Instant now = now();
        if (!now.isBefore(n.getRespondBy()))
            throw new AppException(ListingErrorCode.INVALID_PRICE_NEGOTIATION_STATUS, "Đề xuất giá đã hết hạn phản hồi.");
        if (!open(listing))
            throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_NOT_ALLOWED);
        BigDecimal from = listing.getPriceAmount();
        if (n.getProposedAmount().compareTo(from) >= 0)
            throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_PRICE_CHANGED);

        listing.setPriceAmount(n.getProposedAmount());
        listingRepository.save(listing);
        historyRepository.save(ListingStatusHistory.builder().listingId(listing.getId())
                .fromStatus(listing.getStatus()).toStatus(listing.getStatus())
                .reason("Chấp thuận thương lượng giá: " + from.toPlainString() + " -> " + n.getProposedAmount().toPlainString())
                .changedBy(ownerId).changedByType(ListingStatusActorType.USER).build());

        n.setStatus(PriceNegotiationStatus.ACCEPTED);
        n.setRespondedAt(now);
        PriceNegotiation saved = negotiations.save(n);

        List<PriceNegotiation> contenders = negotiations.findPendingForUpdate(listingId, negotiationId, PriceNegotiationStatus.PENDING);
        int rejected = negotiations.rejectCompetingPending(listingId, negotiationId, PriceNegotiationStatus.PENDING,
                PriceNegotiationStatus.AUTO_REJECTED, AUTO_REJECT_REASON, now, ownerId);
        if (rejected != contenders.size()) throw new IllegalStateException("Competing price proposal set changed during acceptance");
        notifications.enqueue(saved, Event.PRICE_NEGOTIATION_ACCEPTED, Side.RENTER);
        for (PriceNegotiation c : contenders) notifications.enqueue(c, Event.PRICE_NEGOTIATION_AUTO_REJECTED, Side.RENTER);
        log.info("Owner [{}] accepted price [{}] for listing [{}]; auto-rejected [{}] others", ownerId, saved.getProposedAmount(), listingId, rejected);
        return toResponse(saved);
    }

    @Transactional
    public PriceNegotiationResponse reject(String ownerId, String negotiationId, RejectPriceNegotiationRequest req) {
        if (ownerId == null || ownerId.isBlank()) throw new AppException(ErrorCode.UNAUTHENTICATED);
        PriceNegotiation n = negotiations.findByIdForUpdate(negotiationId)
                .orElseThrow(() -> new AppException(ListingErrorCode.PRICE_NEGOTIATION_NOT_FOUND));
        if (!ownerId.equals(n.getOwnerId())) throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_FORBIDDEN);
        if (n.getStatus() != PriceNegotiationStatus.PENDING) throw new AppException(ListingErrorCode.INVALID_PRICE_NEGOTIATION_STATUS);
        n.setStatus(PriceNegotiationStatus.REJECTED);
        n.setRespondedAt(now());
        n.setRejectReason(req != null && req.reason() != null && !req.reason().isBlank()
                ? req.reason().trim() : "Chủ nhà từ chối đề xuất giá.");
        PriceNegotiation saved = negotiations.save(n);
        notifications.enqueue(saved, Event.PRICE_NEGOTIATION_REJECTED, Side.RENTER);
        return toResponse(saved);
    }

    @Transactional
    public PriceNegotiationResponse cancel(String renterId, String negotiationId) {
        if (renterId == null || renterId.isBlank()) throw new AppException(ErrorCode.UNAUTHENTICATED);
        PriceNegotiation n = negotiations.findByIdForUpdate(negotiationId)
                .orElseThrow(() -> new AppException(ListingErrorCode.PRICE_NEGOTIATION_NOT_FOUND));
        if (!renterId.equals(n.getRenterId())) throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_FORBIDDEN);
        if (n.getStatus() != PriceNegotiationStatus.PENDING) throw new AppException(ListingErrorCode.INVALID_PRICE_NEGOTIATION_STATUS);
        n.setStatus(PriceNegotiationStatus.CANCELLED_BY_RENTER);
        return toResponse(negotiations.save(n));
    }

    @Transactional(readOnly = true)
    public PageResponse<PriceNegotiationResponse> getMine(String renterId, String statuses, int page, int size) {
        if (renterId == null || renterId.isBlank()) throw new AppException(ErrorCode.UNAUTHENTICATED);
        Set<PriceNegotiationStatus> wanted = parseStatuses(statuses);
        return page((root, q, cb) -> {
            List<Predicate> p = new ArrayList<>();
            p.add(cb.equal(root.get("renterId"), renterId));
            p.add(cb.isTrue(root.get("active")));
            if (wanted != null) p.add(root.get("status").in(wanted));
            return cb.and(p.toArray(new Predicate[0]));
        }, page, size);
    }

    @Transactional(readOnly = true)
    public PageResponse<PriceNegotiationResponse> getOwner(String ownerId, String listingId, String statuses, int page, int size) {
        if (ownerId == null || ownerId.isBlank()) throw new AppException(ErrorCode.UNAUTHENTICATED);
        Set<PriceNegotiationStatus> wanted = parseStatuses(statuses);
        return page((root, q, cb) -> {
            List<Predicate> p = new ArrayList<>();
            p.add(cb.equal(root.get("ownerId"), ownerId));
            p.add(cb.isTrue(root.get("active")));
            if (listingId != null && !listingId.isBlank()) p.add(cb.equal(root.get("listing").get("id"), listingId));
            if (wanted != null) p.add(root.get("status").in(wanted));
            return cb.and(p.toArray(new Predicate[0]));
        }, page, size);
    }

    /** Comma-separated statuses, e.g. "REJECTED,AUTO_REJECTED"; null/blank means all statuses. */
    static Set<PriceNegotiationStatus> parseStatuses(String raw) {
        if (raw == null || raw.isBlank()) return null;
        Set<PriceNegotiationStatus> out = EnumSet.noneOf(PriceNegotiationStatus.class);
        for (String part : raw.split(",")) {
            String v = part.trim();
            if (v.isEmpty()) continue;
            try { out.add(PriceNegotiationStatus.valueOf(v.toUpperCase(Locale.ROOT))); }
            catch (IllegalArgumentException e) {
                throw new AppException(ErrorCode.INVALID_REQUEST, INVALID_STATUS_MESSAGE);
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** Readable only by the listing owner or the renter; anyone else gets not-found so existence is not leaked. */
    @Transactional(readOnly = true)
    public PriceNegotiationResponse getById(String userId, String negotiationId) {
        if (userId == null || userId.isBlank()) throw new AppException(ErrorCode.UNAUTHENTICATED);
        return negotiations.findById(negotiationId)
                .filter(n -> userId.equals(n.getOwnerId()) || userId.equals(n.getRenterId()))
                .map(this::toResponse)
                .orElseThrow(() -> new AppException(ListingErrorCode.PRICE_NEGOTIATION_NOT_FOUND));
    }

    @Transactional(readOnly = true)
    public PriceNegotiationResponse getMineByListing(String renterId, String listingId) {
        if (renterId == null || renterId.isBlank() || listingId == null || listingId.isBlank()) return null;
        return negotiations.findFirstByListingIdAndRenterIdAndActiveTrueOrderByCreatedAtDesc(listingId, renterId)
                .map(this::toResponse).orElse(null);
    }

    private PageResponse<PriceNegotiationResponse> page(Specification<PriceNegotiation> filter, int page, int size) {
        Specification<PriceNegotiation> spec = (root, query, cb) -> {
            if (query.getResultType() != Long.class && query.getResultType() != long.class) root.fetch("listing", JoinType.INNER);
            return filter.toPredicate(root, query, cb);
        };
        var pageable = PageRequest.of(Math.max(page - 1, 0), Math.min(Math.max(size, 1), 50), Sort.by(Sort.Order.desc("createdAt")));
        var result = negotiations.findAll(spec, pageable);
        Lookups lookups = lookups(result.getContent());
        return new PageResponse<>(result.map(n -> toResponse(n, lookups)));
    }

    // Expiry: one row per transaction so a failing row cannot roll back the batch.
    public int expirePending(Instant now) {
        int expired = 0;
        for (var pending : negotiations.findByStatusAndRespondByLessThanEqual(PriceNegotiationStatus.PENDING, now)) {
            String id = pending.getId();
            try { if (Boolean.TRUE.equals(inRowTransaction(() -> expireOne(id, now)))) expired++; }
            catch (Exception e) { log.error("PRICE_NEGOTIATION_EXPIRE_FAILED negotiation={}", id, e); }
        }
        return expired;
    }

    private <T> T inRowTransaction(Supplier<T> work) {
        return transactionManager == null ? work.get() : new TransactionTemplate(transactionManager).execute(tx -> work.get());
    }

    private Boolean expireOne(String id, Instant now) {
        var n = negotiations.findByIdForUpdate(id).orElseThrow();
        if (n.getStatus() != PriceNegotiationStatus.PENDING || now.isBefore(n.getRespondBy())) return false;
        n.setStatus(PriceNegotiationStatus.EXPIRED);
        negotiations.save(n);
        notifications.enqueueBoth(n, Event.PRICE_NEGOTIATION_EXPIRED);
        return true;
    }

    /** Owner actions that would leave proposals unanswerable (hide, rent out, edit) must wait until every proposal is answered. */
    @Transactional(readOnly = true)
    public void requireNoPending(String listingId) {
        if (negotiations.countActiveByListingIdAndStatus(listingId, PriceNegotiationStatus.PENDING) > 0)
            throw new AppException(ListingErrorCode.PRICE_NEGOTIATION_PENDING);
    }

    /** Called inside a system or admin change (listing already locked): pending proposals close with the given reason. */
    @Transactional
    public int expirePendingForListing(String listingId, String reason) {
        var pending = negotiations.findPendingForUpdate(listingId, "", PriceNegotiationStatus.PENDING);
        Instant at = now();
        for (var n : pending) {
            n.setStatus(PriceNegotiationStatus.EXPIRED);
            n.setRespondedAt(at);
            n.setRejectReason(reason == null || reason.isBlank() ? LISTING_UNAVAILABLE_REASON : reason);
            negotiations.save(n);
            // The owner already gets the listing status notification: tell only the renter, not one alert per proposal.
            notifications.enqueue(n, Event.PRICE_NEGOTIATION_EXPIRED, Side.RENTER);
        }
        return pending.size();
    }

    /** Batch-loaded side data for a set of negotiations: three queries in total, whatever the page size. */
    private record Lookups(Map<String, User> renters, Set<String> verified, Map<String, String> thumbnails) {}

    private Lookups lookups(List<PriceNegotiation> list) {
        if (list.isEmpty()) return new Lookups(Map.of(), Set.of(), Map.of());
        List<String> renterIds = list.stream().map(PriceNegotiation::getRenterId).distinct().toList();
        List<String> listingIds = list.stream().map(PriceNegotiation::getListing).filter(Objects::nonNull)
                .map(Listing::getId).distinct().toList();
        Map<String, User> renters = userRepository.findAllById(renterIds).stream()
                .collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
        Set<String> verified = new HashSet<>(kycRepository.findUserIdsByProviderInAndStatus(
                renterIds, KycPolicy.ACCEPTED_PROVIDERS, KycStatus.VERIFIED));
        return new Lookups(renters, verified, listingIds.isEmpty() ? Map.of() : thumbnails(listingIds));
    }

    // Same pick as the public listing summary cover: cover image first, then by sort order, first public URL.
    private Map<String, String> thumbnails(List<String> listingIds) {
        Map<String, String> out = new HashMap<>();
        listingRepository.findImagesByListingIds(listingIds).stream()
                .sorted(Comparator.comparing(ListingMedia::isCover).reversed().thenComparing(ListingMedia::getSortOrder))
                .forEach(m -> {
                    String url = publicUrl(m.getStorageObject());
                    if (url != null) out.putIfAbsent(m.getListing().getId(), url);
                });
        return out;
    }

    private String publicUrl(StorageObject o) {
        if (o == null || o.getVisibility() != StorageVisibility.PUBLIC) return null;
        return "https://%s.s3.%s.amazonaws.com/%s".formatted(o.getBucketName(), storageProperties.region(), o.getObjectKey());
    }

    private static String displayName(User u) {
        String full = ((u.getFirstName() == null ? "" : u.getFirstName().trim()) + " "
                + (u.getLastName() == null ? "" : u.getLastName().trim())).trim();
        if (!full.isBlank()) return full;
        return u.getUsername() != null && !u.getUsername().isBlank() ? u.getUsername() : "Người thuê";
    }

    private PriceNegotiationResponse toResponse(PriceNegotiation n) {
        return toResponse(n, lookups(List.of(n)));
    }

    // Callers are scoped to the listing owner or the renter themself, so renter avatar/verified may be exposed.
    private PriceNegotiationResponse toResponse(PriceNegotiation n, Lookups lookups) {
        Listing l = n.getListing();
        User renter = lookups.renters().get(n.getRenterId());
        return PriceNegotiationResponse.builder()
                .id(n.getId())
                .listingId(l != null ? l.getId() : null)
                .listingTitle(l != null ? l.getTitle() : null)
                .ownerId(n.getOwnerId())
                .renterId(n.getRenterId())
                .renterName(renter != null ? displayName(renter) : null)
                .proposedAmount(n.getProposedAmount())
                .listingPriceAtRequest(n.getListingPriceAtRequest())
                .currentListingPrice(l != null ? l.getPriceAmount() : null)
                .message(n.getMessage())
                .status(n.getStatus())
                .rejectReason(n.getRejectReason())
                .respondBy(n.getRespondBy())
                .respondedAt(n.getRespondedAt())
                .createdAt(n.getCreatedAt())
                .listingSlug(l != null ? l.getSlug() : null)
                .listingThumbnailUrl(l != null ? lookups.thumbnails().get(l.getId()) : null)
                .renterAvatarUrl(renter != null ? renter.getAvatarUrl() : null)
                .renterVerified(lookups.verified().contains(n.getRenterId()))
                .build();
    }
}
