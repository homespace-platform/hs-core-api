package com.hs.listing.service;

import com.hs.common.advice.entity.AppException;
import com.hs.listing.advice.ListingErrorCode;
import com.hs.listing.dto.ai.AiListingReviewDtos.*;
import com.hs.listing.dto.request.ListingChargeRequest;
import com.hs.listing.dto.response.ListingAddressResponse;
import com.hs.listing.dto.response.ListingDetailResponse;
import com.hs.listing.dto.response.ListingPolicyResponse;
import com.hs.listing.model.Listing;
import com.hs.listing.model.constant.ListingEnums.ChargeType;
import com.hs.listing.model.constant.ListingEnums.MediaType;
import com.hs.listing.model.constant.ListingStatus;
import com.hs.listing.repository.ListingRepository;
import com.hs.user.model.constant.KycStatus;
import com.hs.user.repository.KycVerificationRepository;
import com.hs.user.service.kyc.KycPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;

/** AI pre-moderation of PENDING_REVIEW listings. Approval and rejection always run through the admin methods. */
@Slf4j
@Service
public class ListingAiReviewService {
    public static final String SYSTEM_ACTOR = "SYSTEM";
    static final String AUTO_APPROVE_REASON = "Tự động duyệt bởi AI";
    static final String UNREADABLE_REASON = "AI không đọc được nội dung tin, cần admin duyệt.";
    static final String AUTO_REJECT_PREFIX = "Tin bị từ chối tự động: ";
    /** Smallest admin moderation reason limit (edit decision @Size(max = 1000); status change allows 2000). */
    static final int MAX_DECISION_REASON = 1000;
    private static final Set<String> VERDICTS = Set.of("APPROVE", "MANUAL", "REJECT");

    private final ListingRepository listingRepository;
    private final ListingService listingService;
    private final ListingAdminService adminService;
    private final ListingQueryService queryService;
    private final KycVerificationRepository kycRepository;
    private final TransactionTemplate transaction;
    private final TransactionTemplate stampTransaction;

    public ListingAiReviewService(ListingRepository listingRepository, ListingService listingService,
                                  ListingAdminService adminService, ListingQueryService queryService,
                                  KycVerificationRepository kycRepository, PlatformTransactionManager transactions) {
        this.listingRepository = listingRepository;
        this.listingService = listingService;
        this.adminService = adminService;
        this.queryService = queryService;
        this.kycRepository = kycRepository;
        this.transaction = new TransactionTemplate(transactions);
        this.stampTransaction = new TransactionTemplate(transactions);
        stampTransaction.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
    }

    /** pendingEditId for a pending edit, else the submission instant (truncated to the stored DB precision). */
    public static String reviewKey(Listing listing) {
        if (listing.getPendingEditId() != null) return listing.getPendingEditId();
        return "submit:" + (listing.getSubmittedAt() == null ? null : listing.getSubmittedAt().truncatedTo(ChronoUnit.MICROS));
    }

    public static AdminAiReview adminReview(Listing listing) {
        if (listing.getAiReviewVerdict() == null) return null;
        List<String> reasons = listing.getAiReviewReasons() == null || listing.getAiReviewReasons().isEmpty()
                ? List.of() : List.of(listing.getAiReviewReasons().split("\n"));
        return new AdminAiReview(listing.getAiReviewVerdict(), reasons, listing.getAiReviewedAt(),
                listing.getAiReviewModel(), isCurrent(listing));
    }

    public static boolean isCurrent(Listing listing) {
        return listing.getStatus() == ListingStatus.PENDING_REVIEW && listing.getAiReviewKey() != null
                && listing.getAiReviewKey().equals(reviewKey(listing));
    }

    @Transactional(readOnly = true)
    public List<QueueItem> queue(Integer limit) {
        int size = Math.max(1, Math.min(50, limit == null ? 10 : limit));
        List<QueueItem> items = new ArrayList<>();
        for (Listing listing : listingRepository.findAiReviewCandidates(ListingStatus.PENDING_REVIEW, PageRequest.of(0, size))) {
            String key = reviewKey(listing);
            if (key.equals(listing.getAiReviewKey())) { stampOutOfQueue(listing.getId(), key, false); continue; }
            ListingDetailResponse detail;
            if (listing.getPendingEditId() != null) {
                // Same submitted-content view the admin approves; unreadable edits are left to the admin.
                try {
                    var review = listingService.reviewContent(listing, listingService.pendingEdit(listing));
                    detail = queryService.toDetail(review.listing(), ListingAddressResponse.from(review.address()));
                } catch (AppException e) {
                    log.warn("AI review queue skipped listing {}: {}", listing.getId(), e.getMessage());
                    stampOutOfQueue(listing.getId(), key, true);
                    continue;
                }
            } else {
                detail = queryService.toDetail(listing);
            }
            boolean verified = kycRepository.existsByUserIdAndProviderInAndStatus(
                    listing.getOwnerId(), KycPolicy.ACCEPTED_PROVIDERS, KycStatus.VERIFIED);
            items.add(toItem(listing.getId(), key, listing.getPendingEditId() != null ? "EDIT" : "NEW", verified, detail));
        }
        return items;
    }

    public ReviewResult review(String listingId, ReviewRequest request) {
        validate(request);
        List<String> reasons = request.reasons() == null ? List.of()
                : request.reasons().stream().map(r -> r.replaceAll("\\s*[\\r\\n]+\\s*", " ").trim()).toList();
        String model = request.model() == null || request.model().isBlank() ? null : request.model().trim();
        boolean reject = "REJECT".equals(request.verdict());
        // autoApply only gates auto-approval; a REJECT verdict is always applied.
        boolean apply = reject || ("APPROVE".equals(request.verdict()) && Boolean.TRUE.equals(request.autoApply()));
        try {
            return transaction.execute(tx -> {
                Listing listing = lockCurrent(listingId, request.reviewKey());
                store(listing, request.reviewKey(), request.verdict(), reasons, model);
                if (!apply) {
                    listingRepository.save(listing);
                    return new ReviewResult(false, listing.getStatus().name());
                }
                String editId = listing.getPendingEditId();
                String reason = reject ? rejectReason(reasons) : AUTO_APPROVE_REASON;
                try {
                    // Rejecting a NEW submission via changeStatus(REJECTED) releases its membership reservation.
                    if (editId != null) adminService.decideEdit(SYSTEM_ACTOR, listingId, editId, !reject, reason);
                    else adminService.changeStatus(SYSTEM_ACTOR, listingId,
                            reject ? ListingStatus.REJECTED : ListingStatus.PUBLISHED, reason);
                } catch (AppException e) {
                    throw new ApprovalRejected(e); // rolls back every partial approval change
                }
                return new ReviewResult(true, listing.getStatus().name()); // same managed entity the admin path changed
            });
        } catch (ApprovalRejected rejected) {
            String why = (reject ? "Không thể tự động từ chối: " : "Không thể tự động duyệt: ")
                    + rejected.getCause().getMessage();
            return transaction.execute(tx -> {
                Listing listing = lockCurrent(listingId, request.reviewKey());
                store(listing, request.reviewKey(), "MANUAL", List.of(why.length() > 300 ? why.substring(0, 300) : why), model);
                listingRepository.save(listing);
                return new ReviewResult(false, listing.getStatus().name());
            });
        }
    }

    /** Own committed write so a skipped row leaves the queue instead of blocking its head forever. */
    private void stampOutOfQueue(String listingId, String key, boolean manual) {
        try {
            stampTransaction.executeWithoutResult(tx -> listingRepository.findByIdForUpdate(listingId)
                    .filter(l -> l.getStatus() == ListingStatus.PENDING_REVIEW && key.equals(reviewKey(l)))
                    .ifPresent(l -> {
                        if (manual) store(l, key, "MANUAL", List.of(UNREADABLE_REASON), "core");
                        else l.setAiReviewedAt(Instant.now());
                        listingRepository.save(l);
                    }));
        } catch (RuntimeException e) {
            log.warn("AI review queue could not stamp listing {}: {}", listingId, e.getMessage());
        }
    }

    private Listing lockCurrent(String listingId, String reviewKey) {
        Listing listing = listingRepository.findByIdForUpdate(listingId)
                .orElseThrow(() -> new AppException(ListingErrorCode.LISTING_NOT_FOUND));
        if (listing.getStatus() != ListingStatus.PENDING_REVIEW || !reviewKey.equals(reviewKey(listing)))
            throw new AppException(409, "Bài đăng đã thay đổi hoặc không còn chờ duyệt.", HttpStatus.CONFLICT);
        return listing;
    }

    static String rejectReason(List<String> reasons) {
        String text = (AUTO_REJECT_PREFIX + String.join("; ", reasons)).trim();
        return text.length() <= MAX_DECISION_REASON ? text : text.substring(0, MAX_DECISION_REASON - 1) + "…";
    }

    private static void store(Listing listing, String key, String verdict, List<String> reasons, String model) {
        listing.setAiReviewKey(key);
        listing.setAiReviewVerdict(verdict);
        listing.setAiReviewReasons(String.join("\n", reasons));
        listing.setAiReviewedAt(Instant.now());
        listing.setAiReviewModel(model);
    }

    private static void validate(ReviewRequest r) {
        if (r == null || r.reviewKey() == null || r.reviewKey().isBlank() || r.reviewKey().length() > 100)
            throw badRequest("reviewKey is required (max 100 characters)");
        if (r.verdict() == null || !VERDICTS.contains(r.verdict()))
            throw badRequest("verdict must be APPROVE, MANUAL or REJECT");
        if ("REJECT".equals(r.verdict()) && (r.reasons() == null || r.reasons().isEmpty()))
            throw badRequest("reasons: REJECT needs at least one reason");
        if (r.autoApply() == null) throw badRequest("autoApply is required");
        if (r.reasons() != null) {
            if (r.reasons().size() > 10) throw badRequest("reasons: at most 10 items");
            for (String reason : r.reasons())
                if (reason == null || reason.isBlank() || reason.length() > 300)
                    throw badRequest("reasons: each item must be non-blank and at most 300 characters");
        }
        if (r.model() != null && r.model().length() > 100) throw badRequest("model: at most 100 characters");
    }

    private static AppException badRequest(String message) {
        return new AppException(400, message, HttpStatus.BAD_REQUEST);
    }

    private static QueueItem toItem(String id, String key, String kind, boolean verified, ListingDetailResponse d) {
        var apt = d.apartmentDetail();
        var house = d.houseDetail();
        var office = d.officeDetail();
        var room = d.roomDetail();
        var pricing = d.pricing();
        List<ListingChargeRequest> charges = d.charges() == null ? List.of() : d.charges();
        Map<String, ListingPolicyResponse> policies = new HashMap<>();
        if (d.policies() != null) d.policies().forEach(p -> policies.put(p.code(), p));
        Function<String, String> policy = code -> {
            var p = policies.get(code);
            if (p == null) return null;
            String value = p.displayValue() != null ? p.displayValue() : p.value();
            String note = p.note() == null || p.note().isBlank() ? null : p.note().trim();
            return value == null ? note : note == null ? value : value + " · " + note;
        };
        return new QueueItem(id, key, kind,
                d.category() == null ? null : d.category().name(),
                d.address() == null ? null : d.address().wardId(),
                verified,
                d.media() == null ? 0 : (int) d.media().stream().filter(m -> m.mediaType() == MediaType.IMAGE).count(),
                d.title(), d.description(),
                apt != null ? apt.projectName() : office != null ? office.buildingName() : null,
                apt != null ? apt.buildingBlock() : null,
                apt != null ? apt.unitCode() : room != null ? room.roomCode() : null,
                apt != null ? apt.viewDescription() : null,
                d.areaM2(),
                apt != null ? apt.floorNumber() : office != null ? office.floorNumber() : room != null ? room.floorNumber() : null,
                apt != null ? apt.buildingTotalFloors() : house != null ? house.totalFloors() : null,
                apt != null ? apt.bedroomCount() : house != null ? house.bedroomCount() : null,
                apt != null ? apt.bathroomCount() : house != null ? house.bathroomCount() : null,
                apt != null ? apt.livingRoomCount() : house != null ? house.livingRoomCount() : null,
                apt != null ? apt.kitchenCount() : house != null ? house.kitchenCount() : null,
                apt != null ? apt.maxOccupants() : house != null ? house.maxOccupants() : room != null ? room.maxOccupants() : null,
                apt != null ? name(apt.furnishingStatus()) : house != null ? name(house.furnishingStatus())
                        : room != null ? name(room.furnishingStatus()) : null,
                d.furnishings() == null ? List.of() : d.furnishings().stream()
                        .map(f -> new Asset(f.assetName(), f.conditionNote())).toList(),
                d.customAmenities() == null ? List.of() : d.customAmenities(),
                pricing == null ? null : pricing.amount(),
                pricing == null ? null : name(pricing.unit()),
                pricing == null ? null : pricing.depositMonths(),
                pricing == null ? null : pricing.minimumLeaseMonths(),
                utility(charges, ChargeType.ELECTRICITY), utility(charges, ChargeType.WATER),
                charges.stream().filter(c -> c.chargeType() != ChargeType.ELECTRICITY && c.chargeType() != ChargeType.WATER)
                        .map(c -> new Fee(c.customName() != null && !c.customName().isBlank() ? c.customName() : name(c.chargeType()),
                                c.amount())).toList(),
                new PolicyNotes(policy.apply("petPolicy"), policy.apply("smokingPolicy"), policy.apply("subleasePolicy"),
                        policy.apply("overnightGuestPolicy"), policy.apply("buildingRulesPolicy"),
                        policy.apply("sharedAmenitiesPolicy")));
    }

    private static Utility utility(List<ListingChargeRequest> charges, ChargeType type) {
        return charges.stream().filter(c -> c.chargeType() == type).findFirst()
                .map(c -> new Utility(name(c.billingMethod()), c.amount())).orElse(null);
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }

    /** Business refusal of the admin approve/reject path; carried out of the transaction so it rolls back. */
    private static final class ApprovalRejected extends RuntimeException {
        ApprovalRejected(AppException cause) { super(cause); }
    }
}
