package com.hs.listing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hs.storage.model.constant.StoragePurpose;
import com.hs.common.advice.entity.AppException;
import com.hs.listing.dto.request.*;
import com.hs.listing.dto.response.CreateListingResponse;
import com.hs.listing.model.*;
import com.hs.listing.model.constant.*;
import com.hs.listing.model.constant.ListingEnums.*;
import com.hs.listing.repository.*;
import com.hs.storage.model.StorageObject;
import com.hs.storage.model.constant.StorageStatus;
import com.hs.storage.repository.StorageObjectRepository;
import com.hs.storage.service.StorageService;
import com.hs.listing.model.ListingAddress;
import com.hs.listing.repository.ListingAddressRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class ListingService {
    private static final Set<ListingStatus> CONTENT_REVIEW = Set.of(ListingStatus.PUBLISHED, ListingStatus.RESERVED,
            ListingStatus.RENTED, ListingStatus.HIDDEN, ListingStatus.EXPIRED);
    @org.springframework.beans.factory.annotation.Autowired
    private ObjectMapper mapper;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private RentalRequestService listingSnapshots;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher nearbyEvents;
    @org.springframework.beans.factory.annotation.Autowired
    private com.hs.listing.notification.ListingNotificationWriter notifications;
    private final ListingRepository listingRepository;
    private final ListingAddressRepository addressRepository;
    private final StorageObjectRepository storageObjectRepository;
    private final StorageService storageService;
    private final AmenityRepository amenityRepository;
    private final FurnishingItemRepository furnishingItemRepository;
    private final ListingStatusService listingStatusService;
    private final PropertyBranchRepository branchRepository;
    private final ListingPolicyService policyService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.hs.user.repository.AddressRepository userAddresses;
    @org.springframework.beans.factory.annotation.Autowired
    private com.hs.common.location.VietmapService vietmap;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PriceNegotiationService priceNegotiations;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BranchRoomLinkService roomLinks; // absent only in test contexts that import this service alone

    /** Compatibility for standalone service fixtures; Spring uses the full injected constructor. */
    public ListingService(ListingRepository listings,ListingAddressRepository addresses,StorageObjectRepository storage,
            StorageService storageService,AmenityRepository amenities,FurnishingItemRepository furnishings,
            ListingStatusService statuses,PropertyBranchRepository branches) {
        this(listings,addresses,storage,storageService,amenities,furnishings,statuses,branches,new ListingPolicyService(null));
    }

    @Transactional
    public CreateListingResponse upsert(String ownerId, CreateListingRequest r) {
        if (ownerId == null || ownerId.isBlank())
            throw error(401, "AUTHENTICATION_REQUIRED", "Authentication is required");
        boolean updating = r.id() != null && !r.id().isBlank();
        if (updating && r.duplicateSourceListingId() != null && !r.duplicateSourceListingId().isBlank()) {
            throw error(400, "DUPLICATE_INVALID_REQUEST", "Cannot specify duplicateSourceListingId when updating an existing listing");
        }
        if (r.roomId() != null && (updating || r.roomId().isBlank() || r.branchId() == null || r.branchId().isBlank()))
            throw new AppException(com.hs.listing.advice.ListingErrorCode.LISTING_ROOM_INVALID);
        Listing l = upsertTarget(ownerId, r.id());
        String previousBranchId = l.getBranchId();
        if (updating) {
            if (l.getStatus() == ListingStatus.RENTED && r.submissionAction() == ListingSubmissionAction.SAVE_DRAFT)
                throw new AppException(com.hs.listing.advice.ListingErrorCode.LISTING_HAS_ACTIVE_CONTRACT);
            if (l.getStatus() == ListingStatus.RENTED_EXTERNALLY) {
                throw new AppException(com.hs.listing.advice.ListingErrorCode.LISTING_RENTED_EXTERNALLY);
            }
            // An edit goes to review (accept is blocked meanwhile) and may change the price: answer the proposals first.
            if (l.getStatus() == ListingStatus.PUBLISHED && priceNegotiations != null) priceNegotiations.requireNoPending(l.getId());
        }
        if (updating && (l.getOperationalStatus() == ListingStatus.VIOLATION || CONTENT_REVIEW.contains(l.getOperationalStatus()))) {
            if (r.submissionAction() != ListingSubmissionAction.SUBMIT_FOR_REVIEW)
                throw error(409, "LISTING_EDIT_REVIEW_REQUIRED", "Gửi bản sửa để quản trị viên duyệt.");
            validate(r, l);
            applyContent(new Listing(), ownerId, r); // Check referenced catalogs and media without changing the live listing.
            l.setPendingEditId(UUID.randomUUID().toString());
            l.setPendingEditPayload(writeEdit(r));
            l.setEditRejectionReason(null);
            listingStatusService.beginContentReview(l,ownerId);
            return response(listingRepository.save(l));
        }
        validate(r, l.getId() != null ? l : null);

        if (updating) {
            clearOwnedData(l);
            listingRepository.flush();
        }

        Listing sourceListing = null;
        if (r.duplicateSourceListingId() != null && !r.duplicateSourceListingId().isBlank()) {
            sourceListing = listingRepository.findByIdAndActiveTrue(r.duplicateSourceListingId())
                    .orElseThrow(() -> error(404, "SOURCE_LISTING_NOT_FOUND", "Tin gốc không tồn tại hoặc đã bị xóa"));
            if (!ownerId.equals(sourceListing.getOwnerId())) {
                throw error(403, "SOURCE_LISTING_FORBIDDEN", "Bạn không có quyền nhân bản tin đăng của người khác");
            }
            if (sourceListing.getOperationalStatus() == ListingStatus.VIOLATION) {
                throw new AppException(com.hs.listing.advice.ListingErrorCode.LISTING_LOCKED_BY_VIOLATION);
            }
        }

        applyCommonFields(l, ownerId, r);
        if (!updating) ensureSlug(l);
        attachDetail(l, r);
        attachCatalogs(l, r);
        attachCharges(l, r);
        attachMedia(l, r, ownerId, sourceListing);
        attachViewingSchedule(l, r);
        listingStatusService.applySubmission(
                l, r.submissionAction(), ownerId, ListingStatusActorType.USER);
        Listing saved = listingRepository.save(l);
        linkStorageObjects(saved);
        upsertAddress(saved, ownerId, r.addressSource());
        requireBranchStillActive(saved, previousBranchId);
        if (r.roomId() != null) roomLinks.linkNewListing(saved, ownerId, r.roomId());
        else if (updating) dropRoomLinkOutsideBranch(saved, previousBranchId);
        // A legacy slug changes a unique key, so take branch locks before it can block the room link's FK.
        if (updating) ensureSlug(saved);
        return response(saved);
    }

    @Transactional
    public CreateListingResponse createByAdmin(String adminId, String ownerId, CreateListingRequest request) {
        requireActor(adminId);
        rejectRoomId(request);
        if (ownerId == null || ownerId.isBlank())
            throw error(400, "OWNER_REQUIRED", "ownerId is required");
        validate(request, null);
        Listing listing = new Listing();
        applyContent(listing, ownerId, request);
        ensureSlug(listing);
        listingStatusService.applySubmission(
                listing, request.submissionAction(), adminId, ListingStatusActorType.ADMIN);
        Listing saved = listingRepository.save(listing);
        linkStorageObjects(saved);
        upsertAddress(saved, ownerId, request.addressSource());
        requireBranchStillActive(saved, null);
        // Draft or pending only: creation never claims approval. Suppressed when the admin is the owner.
        notifications.enqueue(saved, adminId, com.hs.listing.notification.ListingNotificationWriter.Event.LISTING_CREATED);
        return response(saved);
    }

    @Transactional
    public CreateListingResponse updateByAdmin(String adminId, String listingId, CreateListingRequest request) {
        requireActor(adminId);
        rejectRoomId(request);
        Listing listing = listingRepository.findByIdForUpdate(listingId)
                .orElseThrow(() -> error(404, "LISTING_NOT_FOUND", "Listing not found"));
        if (listing.getPendingEditId() != null)
            throw error(409, "LISTING_EDIT_PENDING", "Hãy xử lý bản sửa đang chờ duyệt trước.");
        if (listing.getStatus() == ListingStatus.RENTED) {
            throw new AppException(com.hs.listing.advice.ListingErrorCode.LISTING_HAS_ACTIVE_CONTRACT);
        }
        if (listing.getStatus() == ListingStatus.RENTED_EXTERNALLY) {
            throw new AppException(com.hs.listing.advice.ListingErrorCode.LISTING_RENTED_EXTERNALLY);
        }
        // Admin updates preserve status rather than downgrading to a draft. Do not allow a
        // draft-shaped payload to remove policies from a public or awaiting-review listing.
        if (listing.getStatus() != null && Set.of(ListingStatus.PUBLISHED,ListingStatus.PENDING_REVIEW,ListingStatus.RESERVED).contains(listing.getStatus())) {
            var policyTarget = new Listing(); policyTarget.setCategory(request.category());
            policyService.attach(policyTarget,request.policies(),true);
        }
        validate(request, listing);
        String previousBranchId = listing.getBranchId();
        ListingStatus preservedStatus = listing.getStatus();
        java.math.BigDecimal previousPrice = listing.getPriceAmount();
        clearOwnedData(listing);
        listingRepository.flush();
        applyContent(listing, listing.getOwnerId(), request);
        listing.setStatus(preservedStatus);
        if (CONTENT_REVIEW.contains(preservedStatus)) listing.setApprovedEditId(UUID.randomUUID().toString());
        Listing saved = listingRepository.save(listing);
        linkStorageObjects(saved);
        upsertAddress(saved, saved.getOwnerId(), request.addressSource());
        if (saved.getApprovedEditId() != null) captureApprovedSnapshot(saved);
        if (priceNegotiations != null && (!saved.isNegotiable() || saved.getPriceAmount().compareTo(previousPrice) != 0))
            priceNegotiations.expirePendingForListing(saved.getId(), "Quản trị viên đã thay đổi giá hoặc tắt thương lượng của tin đăng.");
        // Policy: every accepted admin save is an update (new snapshot/revision), so separate saves each notify.
        notifications.enqueue(saved, adminId, com.hs.listing.notification.ListingNotificationWriter.Event.LISTING_UPDATED);
        listingStatusService.notifySavedContentUpdated(saved, adminId);
        requireBranchStillActive(saved, previousBranchId);
        dropRoomLinkOutsideBranch(saved, previousBranchId);
        return response(saved);
    }

    private void rejectRoomId(CreateListingRequest request) {
        if (request.roomId() != null) throw new AppException(com.hs.listing.advice.ListingErrorCode.LISTING_ROOM_INVALID);
    }

    /**
     * The branch was validated without a lock. Before a listing moves into one, lock it and look again, so a
     * concurrent delete either sees this listing or makes this write fail.
     */
    private void requireBranchStillActive(Listing listing, String previousBranchId) {
        String branchId = listing.getBranchId();
        if (branchId != null && !branchId.equals(previousBranchId)
                && branchRepository.lockForListingWrite(branchId).filter(active -> !active).isPresent()) {
            throw error(400, "INVALID_BRANCH", "Chi nhánh không tồn tại hoặc không thuộc sở hữu của bạn");
        }
    }

    private void dropRoomLinkOutsideBranch(Listing listing, String previousBranchId) {
        if (roomLinks != null) roomLinks.dropLinkOutsideBranch(listing.getId(), previousBranchId, listing.getBranchId());
    }

    private void applyContent(Listing listing, String ownerId, CreateListingRequest request) {
        Listing sourceListing = null;
        if (request.duplicateSourceListingId() != null && !request.duplicateSourceListingId().isBlank()) {
            sourceListing = listingRepository.findByIdAndActiveTrue(request.duplicateSourceListingId())
                    .orElseThrow(() -> error(404, "SOURCE_LISTING_NOT_FOUND", "Tin gốc không tồn tại hoặc đã bị xóa"));
            if (sourceListing.getOperationalStatus() == ListingStatus.VIOLATION) {
                throw new AppException(com.hs.listing.advice.ListingErrorCode.LISTING_LOCKED_BY_VIOLATION);
            }
        }
        applyCommonFields(listing, ownerId, request);
        attachDetail(listing, request);
        attachCatalogs(listing, request);
        attachCharges(listing, request);
        attachMedia(listing, request, ownerId, sourceListing);
        attachViewingSchedule(listing, request);
    }

    private CreateListingResponse response(Listing listing) {
        return new CreateListingResponse(
                listing.getId(), listing.getSlug(), listing.getStatus(), listing.getTitle(),
                listing.getSubmittedAt(), listing.getPublishedAt(), listing.getPendingEditId(), listing.getOperationalStatus());
    }

    public CreateListingRequest pendingEdit(Listing listing) {
        if (listing.getPendingEditId() == null) return null;
        try { return mapper.readValue(listing.getPendingEditPayload(), CreateListingRequest.class); }
        catch (Exception e) { throw error(409, "LISTING_EDIT_INVALID", "Không đọc được bản sửa đang chờ duyệt."); }
    }

    public String pendingEditAddress(Listing listing) {
        var edit = pendingEdit(listing);
        if (edit == null) return null;
        // Resolve for moderation without saving or changing the current listing address.
        try {
            var target = new ListingAddress();
            var proposed = Listing.builder().branchId(edit.branchId()).build();
            resolveAddress(proposed, listing.getOwnerId(), edit.addressSource(), target);
            return target.getDisplay() == null ? null : target.getDisplay()
                    + (target.getAddressNote() == null || target.getAddressNote().isBlank() ? "" : " · " + target.getAddressNote());
        } catch (RuntimeException e) { return null; }
    }

    public record ReviewContent(Listing listing, ListingAddress address) {}

    /** Resolve the submitted content for the normal admin detail view, without changing live data. */
    public ReviewContent reviewContent(Listing current, CreateListingRequest edit) {
        if (edit == null) return null;
        var proposed = Listing.builder().id(current.getId()).ownerId(current.getOwnerId())
                .status(current.getStatus()).statusReason(current.getStatusReason())
                .reviewOperationalStatus(current.getReviewOperationalStatus()).reviewOriginStatus(current.getReviewOriginStatus())
                .statusChangedAt(current.getStatusChangedAt()).statusChangedBy(current.getStatusChangedBy())
                .submittedAt(current.getSubmittedAt()).publishedAt(current.getPublishedAt()).expiresAt(current.getExpiresAt())
                .version(current.getVersion()).viewCount(current.getViewCount()).build();
        proposed.setActive(current.getActive());
        proposed.setCreatedAt(current.getCreatedAt()); proposed.setCreatedBy(current.getCreatedBy());
        proposed.setUpdatedAt(current.getUpdatedAt()); proposed.setUpdatedBy(current.getUpdatedBy());
        applyContent(proposed, current.getOwnerId(), edit);
        var address = new ListingAddress(); address.setListingId(current.getId());
        resolveAddress(proposed, current.getOwnerId(), edit.addressSource(), address);
        return new ReviewContent(proposed, address);
    }

    @Transactional
    public Listing decideEdit(String adminId, String id, String editId, boolean approve, String reason) {
        requireActor(adminId);
        Listing listing = listingRepository.findByIdForUpdate(id)
                .orElseThrow(() -> error(404, "LISTING_NOT_FOUND", "Không tìm thấy bài đăng."));
        if (editId == null || !editId.equals(listing.getPendingEditId()))
            throw error(409, "LISTING_EDIT_STALE", "Bản sửa đã thay đổi hoặc đã được xử lý.");
        String previousBranchId = listing.getBranchId();
        boolean violationReview = listing.getOperationalStatus() == ListingStatus.VIOLATION;
        if (approve) {
            if (!violationReview && !CONTENT_REVIEW.contains(listing.getOperationalStatus()))
                throw error(409, "LISTING_EDIT_BLOCKED", "Trạng thái hiện tại không cho phép duyệt bản sửa.");
            CreateListingRequest edit = pendingEdit(listing);
            validate(edit, listing);
            clearOwnedData(listing);
            listingRepository.flush();
            applyContent(listing, listing.getOwnerId(), edit);
            linkStorageObjects(listing);
            listing.setApprovedEditId(editId);
            listing.setEditRejectionReason(null);
            upsertAddress(listing, listing.getOwnerId(), edit.addressSource());
            captureApprovedSnapshot(listing);
        } else {
            if (reason == null || reason.isBlank())
                throw error(400, "LISTING_EDIT_REASON_REQUIRED", "Nhập lý do từ chối bản sửa.");
            listing.setEditRejectionReason(reason.trim());
        }
        listingStatusService.finishContentReview(listing,adminId,approve,reason);
        listing.setPendingEditId(null);
        listing.setPendingEditPayload(null);
        Listing saved = listingRepository.save(listing);
        // Driven by the decision and the captured editId, not by the resulting listing status.
        // Keep the correction result in the owner's inbox even if they also moderated the listing.
        notifications.enqueue(saved, violationReview ? null : adminId, approve
                ? com.hs.listing.notification.ListingNotificationWriter.Event.LISTING_EDIT_APPROVED
                : com.hs.listing.notification.ListingNotificationWriter.Event.LISTING_EDIT_REJECTED, editId, null);
        if (approve) {
            listingStatusService.notifySavedContentUpdated(saved, adminId);
            requireBranchStillActive(saved, previousBranchId);
            dropRoomLinkOutsideBranch(saved, previousBranchId);
        }
        return saved;
    }

    private void captureApprovedSnapshot(Listing listing) {
        listingRepository.flush();
        String snapshot = listingSnapshots.buildListingSnapshotJson(listing);
        if (snapshot == null || snapshot.isBlank())
            throw error(409, "LISTING_SNAPSHOT_FAILED", "Không thể lưu bản bài đăng đã duyệt. Vui lòng thử lại.");
        listing.setApprovedContractSnapshot(snapshot);
    }

    public void capturePublicationApproval(Listing listing) {
        listing.setApprovedEditId(UUID.randomUUID().toString());
        captureApprovedSnapshot(listing);
    }

    private String writeEdit(CreateListingRequest edit) {
        try { return mapper.writeValueAsString(edit); }
        catch (Exception e) { throw error(400, "LISTING_EDIT_INVALID", "Không thể lưu bản sửa."); }
    }

    /** Slug is assigned once (creation, or first save of a legacy row) and never changed by later edits. */
    void ensureSlug(Listing l) {
        if (l.getSlug() == null) l.setSlug(ListingSlugGenerator.generate(l.getTitle(), listingRepository::existsBySlug));
    }

    private void requireActor(String actorId) {
        if (actorId == null || actorId.isBlank())
            throw error(401, "AUTHENTICATION_REQUIRED", "Authentication is required");
    }

    private Listing upsertTarget(String ownerId, String listingId) {
        if (listingId == null || listingId.isBlank())
            return new Listing();
        Listing listing = listingRepository.findByIdForUpdate(listingId)
                .orElseThrow(() -> error(404, "LISTING_NOT_FOUND", "Listing not found"));
        if (!ownerId.equals(listing.getOwnerId()))
            throw error(403, "LISTING_FORBIDDEN", "Listing belongs to another user");
        return listing;
    }

    private void applyCommonFields(Listing l, String ownerId, CreateListingRequest r) {
        ListingPricingRequest p = r.pricing();
        l.setOwnerId(ownerId);
        if (r.branchId() != null && !r.branchId().isBlank()) {
            PropertyBranch branch = branchRepository.findByIdAndOwnerIdAndActiveTrue(r.branchId(), ownerId)
                    .orElseThrow(() -> error(400, "INVALID_BRANCH", "Chi nhánh không tồn tại hoặc không thuộc sở hữu của bạn"));
            l.setBranchId(branch.getId());
        } else {
            l.setBranchId(null);
        }
        l.setTitle(r.title().trim());
        l.setDescription(r.description().trim());
        l.setCategory(r.category());
        l.setAvailableFrom(r.availableFrom());
        l.setAreaM2(r.areaM2());
        l.setMaxMotorbikeCount(r.maxMotorbikeCount());
        l.setMaxCarCount(r.maxCarCount());
        l.setPriceAmount(p.amount());
        l.setCurrency(
                p.currency() == null || p.currency().isBlank() ? "VND" : p.currency().trim().toUpperCase(Locale.ROOT));
        l.setPriceUnit(p.unit());
        l.setNegotiable(p.negotiable());
        l.setDepositType(p.depositType());
        l.setDepositAmount(p.depositAmount());
        l.setDepositMonths(p.depositMonths());
        l.setPaymentCycle(p.paymentCycle());
        l.setMinimumLeaseMonths(p.minimumLeaseMonths());
        l.setManagementFeeIncluded(p.managementFeeIncluded());
        l.setActive(true);
        policyService.attach(l,r.policies(),r.submissionAction() == ListingSubmissionAction.SUBMIT_FOR_REVIEW);
    }

    private void clearOwnedData(Listing l) {
        l.setApartmentDetail(null);
        l.setHouseDetail(null);
        l.setOfficeDetail(null);
        l.setCommercialDetail(null);
        l.setRoomDetail(null);
        l.getMedia().clear();
        l.getCharges().clear();
        l.getCustomAmenities().clear();
        l.getPolicies().clear();
        l.getAmenities().clear();
        l.getFurnishings().clear();
        l.getViewingDays().clear();
        l.getViewingSlots().clear();
    }

    private void attachViewingSchedule(Listing l, CreateListingRequest r) {
        if (r.viewingDays() != null)
            l.getViewingDays().addAll(r.viewingDays());
        if (r.viewingSlots() != null)
            l.getViewingSlots().addAll(r.viewingSlots());
    }

    private void linkStorageObjects(Listing listing) {
        for (ListingMedia media : listing.getMedia()) {
            StorageObject object = media.getStorageObject();
            object.setReferenceType("LISTING");
            object.setReferenceId(listing.getId());
        }
    }

    private void validate(CreateListingRequest r, Listing existing) {
        if (existing != null && existing.getCategory() != null && existing.getCategory() != r.category())
            throw error(409, "LISTING_CATEGORY_READ_ONLY", "Không thể thay đổi loại hình sau khi tạo bài đăng.");
        Listing policyTarget = new Listing(); policyTarget.setCategory(r.category());
        policyService.attach(policyTarget,r.policies(),r.submissionAction() == ListingSubmissionAction.SUBMIT_FOR_REVIEW);
        if (r.duplicateSourceListingId() != null && !r.duplicateSourceListingId().isBlank()) {
            if (r.id() != null && !r.id().isBlank()) {
                throw error(400, "DUPLICATE_INVALID_REQUEST", "Cannot specify duplicateSourceListingId when updating an existing listing");
            }
        }
        if (r.availableFrom() == null) {
            invalid("availableFrom", "REQUIRED");
        }
        if (r.availableFrom() != null && r.availableFrom().isBefore(LocalDate.now())) {
            boolean isUnchangedExisting = existing != null && existing.getAvailableFrom() != null
                    && existing.getAvailableFrom().equals(r.availableFrom());
            if (!isUnchangedExisting) {
                invalid("availableFrom", "CANNOT_BE_IN_PAST");
            }
        }
        if (r.category() != ListingCategory.HOUSE && r.category() != ListingCategory.APARTMENT && r.category() != ListingCategory.ROOM) {
            throw error(400, "UNSUPPORTED_CATEGORY", "Only HOUSE, APARTMENT, and ROOM are supported");
        }
        int details = (r.apartmentDetail() != null ? 1 : 0) + (r.houseDetail() != null ? 1 : 0)
                + (r.roomDetail() != null ? 1 : 0);
        if (r.officeDetail() != null || r.commercialDetail() != null || details != 1 || switch (r.category()) {
            case APARTMENT -> r.apartmentDetail() == null;
            case HOUSE -> r.houseDetail() == null;
            case ROOM -> r.roomDetail() == null;
            default -> true;
        })
            throw error(409, "DETAIL_CATEGORY_CONFLICT", "Exactly one matching detail is required");
        if (r.category() == ListingCategory.ROOM) {
            String roomCode = r.roomDetail().roomCode();
            if (roomCode == null || roomCode.isBlank())
                invalid("roomDetail.roomCode", "REQUIRED");
            if (roomCode.length() > 255)
                invalid("roomDetail.roomCode", "TOO_LONG");
        }
        Set<PriceUnit> units = switch (r.category()) {
            case APARTMENT, HOUSE -> Set.of(PriceUnit.MONTH);
            case ROOM -> Set.of(PriceUnit.ROOM_MONTH, PriceUnit.PERSON_MONTH, PriceUnit.MONTH);
            default -> throw error(400, "UNSUPPORTED_CATEGORY", "Unsupported category: " + r.category());
        };
        if (!units.contains(r.pricing().unit()))
            invalid("pricing.unit", "INVALID_PRICE_UNIT");
        if (r.pricing().amount() == null)
            invalid("pricing.amount", "REQUIRED");
        if (r.pricing().amount() != null && r.pricing().amount().compareTo(BigDecimal.ZERO) <= 0)
            invalid("pricing.amount", "MUST_BE_POSITIVE");
        var p = r.pricing();
        if (p.paymentCycle() != PaymentCycle.MONTHLY)
            invalid("pricing.paymentCycle", "ONLY_MONTHLY_ALLOWED");
        if (p.depositType() == DepositType.NEGOTIABLE)
            invalid("pricing.depositType", "NEGOTIABLE_NOT_ALLOWED");
        boolean depositOk = switch (p.depositType()) {
            case FIXED_AMOUNT -> p.depositAmount() != null && p.depositMonths() == null;
            case MONTH_COUNT -> p.depositMonths() != null && p.depositAmount() == null;
            case NONE -> p.depositAmount() == null && p.depositMonths() == null;
            case NEGOTIABLE -> false;
        };
        if (!depositOk)
            invalid("pricing.depositType", "INVALID_DEPOSIT");
        if (r.charges() != null)
            for (var c : r.charges()) {
                if (c.chargeType() == ChargeType.OTHER && (c.customName() == null || c.customName().isBlank()))
                    invalid("charges.customName", "REQUIRED");
                if (c.chargeType() == ChargeType.OVERTIME_AIR_CONDITIONING)
                    invalid("charges.chargeType", "INVALID_FOR_CATEGORY");
                if (c.chargeType() == null || c.billingMethod() == null
                        || !com.hs.listing.model.constant.ChargeMethodRules.methods(c.chargeType().name()).contains(c.billingMethod().name()))
                    invalid("charges.billingMethod", "INVALID_FOR_CHARGE_TYPE");
            }
        for (var m : r.media()) {
            boolean hasStorage = m.storageObjectId() != null && !m.storageObjectId().isBlank();
            boolean hasSource = m.sourceMediaId() != null && !m.sourceMediaId().isBlank();
            if (!hasStorage && !hasSource) {
                invalid("media", "STORAGE_OR_SOURCE_REQUIRED");
            }
            if (hasSource && (r.duplicateSourceListingId() == null || r.duplicateSourceListingId().isBlank())) {
                invalid("media.sourceMediaId", "SOURCE_LISTING_REQUIRED");
            }
        }
        long images = r.media().stream().filter(m -> m.mediaType() == MediaType.IMAGE).count(),
                covers = r.media().stream().filter(ListingMediaRequest::cover).count();
        if (images == 0)
            invalid("media", "IMAGE_REQUIRED");
        if (covers > 1)
            invalid("media", "MULTIPLE_COVERS");
        if (r.media().stream().anyMatch(m -> m.cover() && m.mediaType() != MediaType.IMAGE))
            invalid("media.cover", "COVER_MUST_BE_IMAGE");
        var source = r.addressSource();
        if (source.type() == AddressSourceType.SAVED && (source.savedAddressId() == null || source.address() != null))
            invalid("addressSource", "INVALID_SAVED_SOURCE");
        if (source.type() == AddressSourceType.NEW && (source.address() == null || source.savedAddressId() != null))
            invalid("addressSource", "INVALID_NEW_SOURCE");
    }

    private void attachDetail(Listing l, CreateListingRequest r) {
        switch (r.category()) {
            case APARTMENT -> {
                var d = new ListingApartmentDetail();
                BeanUtils.copyProperties(r.apartmentDetail(), d);
                d.setListing(l);
                l.setApartmentDetail(d);
            }
            case HOUSE -> {
                var d = new ListingHouseDetail();
                BeanUtils.copyProperties(r.houseDetail(), d);
                d.setListing(l);
                l.setHouseDetail(d);
            }

            case ROOM -> {
                var src = Objects.requireNonNull(r.roomDetail(), "roomDetail");
                var d = new ListingRoomDetail();
                d.setRoomCode(src.roomCode().trim());
                d.setFloorNumber(src.floorNumber());
                d.setRestroomType(src.restroomType());
                d.setKitchenType(src.kitchenType());
                d.setHasWindow(src.hasWindow());
                // Map tường minh — tránh BeanUtils bỏ sót field record (balconyType)
                BalconyType balcony = src.balconyType() != null ? src.balconyType() : BalconyType.NONE;
                d.setBalconyType(balcony);
                d.setHasBalcony(balcony != BalconyType.NONE);
                d.setHasMezzanine(src.hasMezzanine());
                d.setFurnishingStatus(src.furnishingStatus());
                d.setAccessType(src.accessType());
                d.setAccessHoursType(src.accessHoursType());
                d.setElectricMeterType(src.electricMeterType());
                d.setWaterMeterType(src.waterMeterType());
                d.setMaxOccupants(src.maxOccupants());
                d.setMaxVehicles(src.maxVehicles());
                d.setParkingPolicy(src.parkingPolicy());
                d.setListing(l);
                l.setRoomDetail(d);
            }
        }
    }

    private void attachCatalogs(Listing listing, CreateListingRequest request) {
        Map<String, Amenity> amenitiesByKey = new HashMap<>();
        for (Amenity amenity : amenityRepository.findAllByActiveTrue()) {
            amenitiesByKey.put(catalogKey(amenity.getCode()), amenity);
            amenitiesByKey.put(catalogKey(amenity.getName()), amenity);
        }
        if (request.amenityCodes() != null) {
            for (String value : request.amenityCodes()) {
                if ("PETS_ALLOWED".equalsIgnoreCase(value)) invalid("amenityCodes","PETS_MOVED_TO_POLICIES");
                if (value == null || value.isBlank())
                    continue;
                Amenity amenity = amenitiesByKey.get(catalogKey(value));
                if (amenity == null) {
                    addCustomAmenity(listing, value);
                } else {
                    if (!amenity.getCategories().contains(request.category()))
                        invalid("amenityCodes", "INVALID_FOR_CATEGORY");
                    listing.getAmenities().add(amenity);
                }
            }
        }
        if (request.customAmenities() != null) {
            for (String name : request.customAmenities())
                addCustomAmenity(listing, name);
        }
        attachFurnishings(listing, request);
    }

    /**
     * Bảng kiểm kê trang thiết bị bàn giao. Mỗi dòng có thể tham chiếu catalog
     * (itemCode) hoặc là tài sản nhập tay; assetName luôn được chốt lại trên
     * listing để hợp đồng render đúng tên tại thời điểm đăng tin.
     */
    private void attachFurnishings(Listing listing, CreateListingRequest request) {
        var rows = request.furnishings() == null ? List.<ListingFurnishingRequest>of() : request.furnishings();
        if (rows.isEmpty()) {
            if (requiresFurnishingInventory(request))
                invalid("furnishings", "REQUIRED");
            return;
        }
        Map<String, FurnishingItem> furnishingsByKey = new HashMap<>();
        for (FurnishingItem item : furnishingItemRepository.findAllByActiveTrue()) {
            furnishingsByKey.put(catalogKey(item.getCode()), item);
            furnishingsByKey.put(catalogKey(item.getName()), item);
        }
        int sortOrder = 0;
        for (ListingFurnishingRequest row : rows) {
            FurnishingItem item = null;
            if (row.itemCode() != null && !row.itemCode().isBlank()) {
                item = furnishingsByKey.get(catalogKey(row.itemCode()));
                if (item == null)
                    throw error(404, "FURNISHING_NOT_FOUND", "Furnishing item not found: " + row.itemCode());
                if (!item.getCategories().contains(request.category()))
                    invalid("furnishings.itemCode", "INVALID_FOR_CATEGORY");
            }
            String assetName = row.assetName() == null || row.assetName().isBlank()
                    ? (item == null ? null : item.getName())
                    : row.assetName().trim();
            if (assetName == null || assetName.isBlank())
                invalid("furnishings.assetName", "REQUIRED");
            var asset = new ListingFurnishingAsset();
            asset.setListing(listing);
            asset.setFurnishingItem(item);
            asset.setItemCode(item == null ? null : item.getCode());
            asset.setAssetName(assetName);
            asset.setQuantity(row.quantity());
            asset.setHandoverCondition(row.handoverCondition());
            asset.setConditionNote(
                    row.conditionNote() == null || row.conditionNote().isBlank() ? null : row.conditionNote().trim());
            asset.setSortOrder(sortOrder++);
            listing.getFurnishings().add(asset);
        }
    }

    /**
     * Tin bàn giao thô được phép để trống bảng thiết bị; mọi mức bàn giao có nội
     * thất đều phải kê khai để làm biên bản bàn giao trong hợp đồng.
     */
    private boolean requiresFurnishingInventory(CreateListingRequest r) {
        return switch (r.category()) {
            case APARTMENT -> isFurnished(r.apartmentDetail().furnishingStatus());
            case HOUSE -> isFurnished(r.houseDetail().furnishingStatus());
            case ROOM -> isFurnished(r.roomDetail().furnishingStatus());
            default -> false;
        };
    }

    private boolean isFurnished(FurnishingStatus status) {
        return status != null && status != FurnishingStatus.UNFURNISHED;
    }

    private void addCustomAmenity(Listing listing, String name) {
        if (name == null || name.isBlank())
            return;
        var item = new ListingCustomAmenity();
        item.setListing(listing);
        item.setName(name.trim());
        listing.getCustomAmenities().add(item);
    }

    private String catalogKey(String value) {
        return value.trim().toUpperCase(Locale.ROOT);
    }

    private void attachCharges(Listing l, CreateListingRequest r) {
        // Branch fees only prefill a new listing form; each listing stores its own approved price table.
        if (r.charges() == null)
            return;
        for (var q : r.charges()) {
            var c = new ListingCharge();
            BeanUtils.copyProperties(q, c);
            c.setListing(l);
            if (c.getCurrency() == null)
                c.setCurrency("VND");
            l.getCharges().add(c);
        }
    }

    private void attachMedia(Listing l, CreateListingRequest r, String ownerId, Listing sourceListing) {
        Set<String> seen = new HashSet<>();
        List<String> copiedS3Keys = new ArrayList<>();
        Map<String, ListingMedia> sourceMediaMap = (sourceListing != null && sourceListing.getMedia() != null)
                ? sourceListing.getMedia().stream().collect(Collectors.toMap(ListingMedia::getId, java.util.function.Function.identity()))
                : Collections.emptyMap();

        try {
            for (var q : r.media()) {
                boolean hasStorageId = q.storageObjectId() != null && !q.storageObjectId().isBlank();
                boolean hasSourceMediaId = q.sourceMediaId() != null && !q.sourceMediaId().isBlank();

                StorageObject storageObject;
                if (hasSourceMediaId) {
                    if (sourceListing == null) {
                        invalid("media.sourceMediaId", "SOURCE_LISTING_REQUIRED");
                    }
                    if (!seen.add("src:" + q.sourceMediaId())) {
                        invalid("media.sourceMediaId", "DUPLICATE");
                    }
                    ListingMedia srcMedia = sourceMediaMap.get(q.sourceMediaId());
                    if (srcMedia == null) {
                        throw error(400, "INVALID_SOURCE_MEDIA", "Source media does not belong to the source listing");
                    }
                    StorageObject srcObj = srcMedia.getStorageObject();
                    if (srcObj == null || !Boolean.TRUE.equals(srcObj.getActive()) || srcObj.getStatus() != StorageStatus.READY) {
                        invalid("media.sourceMediaId", "NOT_READY");
                    }
                    if (!ownerId.equals(srcObj.getOwnerId())) {
                        throw error(403, "STORAGE_OBJECT_FORBIDDEN", "Storage object belongs to another user");
                    }
                    if (srcMedia.getMediaType() != q.mediaType()) {
                        invalid("media.mediaType", "CONTENT_TYPE_MISMATCH");
                    }
                    StoragePurpose expectedPurpose = q.mediaType() == MediaType.IMAGE ? StoragePurpose.LISTING_IMAGE
                            : StoragePurpose.LISTING_VIDEO;

                    var copyResp = storageService.copyObject(
                            srcObj.getId(),
                            ownerId,
                            "LISTING",
                            l.getId(),
                            expectedPurpose);

                    storageObject = storageObjectRepository.findById(copyResp.id())
                            .orElseThrow(() -> error(500, "STORAGE_COPY_FAILED", "Failed to load copied storage object"));
                    copiedS3Keys.add(storageObject.getObjectKey());
                } else {
                    if (!seen.add(q.storageObjectId()))
                        invalid("media.storageObjectId", "DUPLICATE");
                    StorageObject s = storageObjectRepository.findById(q.storageObjectId())
                            .orElseThrow(() -> error(404, "STORAGE_OBJECT_NOT_FOUND", "Storage object not found"));
                    if (!ownerId.equals(s.getOwnerId()))
                        throw error(403, "STORAGE_OBJECT_FORBIDDEN", "Storage object belongs to another user");
                    if (s.getStatus() != StorageStatus.READY || !Boolean.TRUE.equals(s.getActive()))
                        invalid("media.storageObjectId", "NOT_READY");
                    StoragePurpose expectedPurpose = q.mediaType() == MediaType.IMAGE ? StoragePurpose.LISTING_IMAGE
                            : StoragePurpose.LISTING_VIDEO;
                    if (s.getPurpose() != expectedPurpose)
                        invalid("media.storageObjectId", "INVALID_STORAGE_PURPOSE");
                    if ((q.mediaType() == MediaType.IMAGE && !s.getContentType().startsWith("image/"))
                            || (q.mediaType() == MediaType.VIDEO && !s.getContentType().startsWith("video/")))
                        invalid("media.mediaType", "CONTENT_TYPE_MISMATCH");
                    storageObject = s;
                }

                var m = new ListingMedia();
                m.setListing(l);
                m.setStorageObject(storageObject);
                m.setMediaType(q.mediaType());
                m.setSortOrder(q.sortOrder());
                m.setCover(q.cover());
                m.setMediaUrl(storageObject.getObjectKey());
                l.getMedia().add(m);
            }
        } catch (Exception e) {
            for (String key : copiedS3Keys) {
                try {
                    storageService.deleteS3ObjectDirect(key);
                } catch (Exception ex) {
                    // ignore cleanup error
                }
            }
            throw e;
        }
    }

    private void upsertAddress(Listing listing, String ownerId, ListingAddressSourceRequest source) {
        String listingId=listing.getId();
        ListingAddress target = addressRepository.findByListingId(listingId).orElseGet(ListingAddress::new);
        resolveAddress(listing, ownerId, source, target);
        target.setListingId(listingId);
        target.setActive(true);
        addressRepository.save(target);
        if (nearbyEvents != null && listing.getStatus() == ListingStatus.PUBLISHED)
            nearbyEvents.publishEvent(new com.hs.listing.nearby.NearbyTypes.ScanChanged(listing.getId()));
    }

    private void resolveAddress(Listing listing, String ownerId, ListingAddressSourceRequest source, ListingAddress target) {
        if (listing.getBranchId()!=null) {
            PropertyBranch branch=branchRepository.findByIdAndOwnerIdAndActiveTrue(listing.getBranchId(),ownerId)
                .orElseThrow(() -> error(403,"BRANCH_FORBIDDEN","Chi nhánh không thuộc tài khoản của bạn."));
            if(branch.getAddress()==null || branch.getAddress().getRefId()==null)
                throw error(400,"BRANCH_ADDRESS_REQUIRED","Vui lòng cập nhật địa chỉ Vietmap của chi nhánh trước.");
            target.copyAddressFrom(branch.getAddress());
        } else if (source.type() == AddressSourceType.SAVED) {
            if (source.savedAddressId() == null)
                invalid("addressSource.savedAddressId", "REQUIRED");
            com.hs.user.model.Address saved = userAddresses.findById(source.savedAddressId())
                    .orElseThrow(() -> error(404, "ADDRESS_NOT_FOUND", "ListingAddress not found"));
            if (!Boolean.TRUE.equals(saved.getActive()) || saved.getUser() == null || !ownerId.equals(saved.getUser().getId()))
                throw error(403, "ADDRESS_FORBIDDEN", "ListingAddress belongs to another user");
            target.copyAddressFrom(saved);
        } else {
            if (source.address() == null)
                invalid("addressSource.address", "REQUIRED");
            vietmap.apply(target, source.address().refId(), source.address().addressNote());
        }
    }

    private Set<String> normalized(List<String> values) {
        if (values == null)
            return Set.of();
        Set<String> s = new LinkedHashSet<>();
        for (String v : values)
            if (v != null && !v.isBlank())
                s.add(v.trim().toUpperCase());
        return s;
    }

    private void invalid(String field, String code) {
        throw new AppException(
                422,
                field + " [" + code + "]: " + validationMessage(field, code),
                HttpStatus.UNPROCESSABLE_ENTITY);
    }

    private String validationMessage(String field, String code) {
        return switch (code) {
            case "REQUIRED" -> field + " is required";
            case "INVALID_FOR_CATEGORY" -> field + " is not allowed for this listing category";
            case "CANNOT_BE_IN_PAST" -> "Ngày có thể vào thuê / bàn giao không được ở trong quá khứ";
            default -> field + " is invalid";
        };
    }

    private AppException error(int status, String code, String message) {
        return new AppException(status, message, HttpStatus.valueOf(status));
    }
}
