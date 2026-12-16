package com.hs.listing.service;
import com.hs.listing.model.Listing;
import com.hs.listing.model.constant.*;
import com.hs.listing.notification.*;
import com.hs.listing.dto.request.CreateListingRequest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.Optional;
import java.util.List;
import com.hs.common.advice.entity.AppException; import com.hs.listing.repository.*; import com.hs.storage.repository.StorageObjectRepository; import com.hs.listing.repository.ListingAddressRepository; import org.junit.jupiter.api.Test; import static org.junit.jupiter.api.Assertions.*; import static org.mockito.Mockito.*;
class ListingServiceTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=com.hs.listing.model.constant.ListingStatus.class,
            names={"DRAFT","PENDING_REVIEW","PUBLISHED","RESERVED","RENTED","REJECTED","HIDDEN","EXPIRED"})
    void existingListingCategoryCannotChangeInAnyEditableState(com.hs.listing.model.constant.ListingStatus status) {
        var repository=mock(ListingRepository.class);
        var statuses=mock(ListingStatusService.class);
        var listing=com.hs.listing.model.Listing.builder().id("listing").ownerId("owner")
                .category(com.hs.listing.model.constant.ListingCategory.HOUSE).status(status).build();
        when(repository.findByIdForUpdate("listing")).thenReturn(java.util.Optional.of(listing));
        var service=new ListingService(repository,mock(ListingAddressRepository.class),mock(StorageObjectRepository.class),
                mock(com.hs.storage.service.StorageService.class),mock(AmenityRepository.class),mock(FurnishingItemRepository.class),statuses,mock(PropertyBranchRepository.class));
        var request=createDummyRequest(null,"listing","R202",com.hs.listing.model.constant.ListingSubmissionAction.SUBMIT_FOR_REVIEW);
        var error=assertThrows(AppException.class,()->service.upsert("owner",request));
        assertEquals(409,error.getStatusCode().value());
        assertTrue(error.getMessage().contains("Không thể thay đổi loại hình"));
        assertEquals(com.hs.listing.model.constant.ListingCategory.HOUSE,listing.getCategory());
        assertNull(listing.getPendingEditId());verify(repository,never()).save(any());verify(repository,never()).flush();verifyNoInteractions(statuses);
    }
    @Test void adminCannotChangeAnExistingListingCategoryEither() {
        var repository=mock(ListingRepository.class);
        var listing=com.hs.listing.model.Listing.builder().id("listing").ownerId("owner")
                .category(com.hs.listing.model.constant.ListingCategory.HOUSE).status(com.hs.listing.model.constant.ListingStatus.DRAFT).build();
        when(repository.findByIdForUpdate("listing")).thenReturn(java.util.Optional.of(listing));
        var service=new ListingService(repository,mock(ListingAddressRepository.class),mock(StorageObjectRepository.class),
                mock(com.hs.storage.service.StorageService.class),mock(AmenityRepository.class),mock(FurnishingItemRepository.class),mock(ListingStatusService.class),mock(PropertyBranchRepository.class));
        assertThrows(AppException.class,()->service.updateByAdmin("admin","listing",createDummyRequest(null,"listing")));
        assertEquals(com.hs.listing.model.constant.ListingCategory.HOUSE,listing.getCategory());
        verify(repository,never()).save(any());verify(repository,never()).flush();
    }
    @org.junit.jupiter.api.Test
    void adminCannotRemoveRequiredPoliciesFromPublishedListingUsingDraftAction() {
        var repository = mock(ListingRepository.class);
        var listing = new com.hs.listing.model.Listing(); listing.setId("published"); listing.setOwnerId("owner");
        listing.setStatus(com.hs.listing.model.constant.ListingStatus.PUBLISHED);
        when(repository.findByIdForUpdate("published")).thenReturn(java.util.Optional.of(listing));
        var service = new ListingService(repository,mock(ListingAddressRepository.class),mock(StorageObjectRepository.class),
                mock(com.hs.storage.service.StorageService.class),mock(AmenityRepository.class),mock(FurnishingItemRepository.class),mock(ListingStatusService.class),mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));
        assertThrows(com.hs.common.advice.entity.AppException.class,() -> service.updateByAdmin("admin","published",createDummyRequest(null,"published")));
        verify(repository,never()).flush(); verify(repository,never()).save(any());
    }
    @Test
    void rejectsUnauthenticatedUpsert() {
        ListingService service = new ListingService(mock(ListingRepository.class), mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));
        AppException ex = assertThrows(AppException.class, () -> service.upsert(null, null));
        assertEquals(401, ex.getStatusCode().value());
    }

    @Test
    void rejectsOfficeAndCommercialSpaceCategories() {
        ListingService service = new ListingService(mock(ListingRepository.class), mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        var pricing = new com.hs.listing.dto.request.ListingPricingRequest(
                java.math.BigDecimal.valueOf(10000000), "VND", com.hs.listing.model.constant.PriceUnit.MONTH,
                false, com.hs.listing.model.constant.DepositType.FIXED_AMOUNT,
                java.math.BigDecimal.valueOf(20000000), null,
                com.hs.listing.model.constant.PaymentCycle.MONTHLY, 12, false);

        var addressSource = new com.hs.listing.dto.request.ListingAddressSourceRequest(
                com.hs.listing.model.constant.ListingEnums.AddressSourceType.NEW, null, null);

        var officeReq = new com.hs.listing.dto.request.CreateListingRequest(
                null, null, com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT,
                "Office test", "Office test description",
                com.hs.listing.model.constant.ListingCategory.OFFICE,
                java.time.LocalDate.now(), java.math.BigDecimal.valueOf(50),
                null, null,
                pricing, null, null, null, null, null, null, null, null, null,
                addressSource, java.util.List.of(), java.util.List.of(), java.util.List.of());

        AppException exOffice = assertThrows(AppException.class, () -> service.upsert("owner-1", officeReq));
        assertEquals(400, exOffice.getStatusCode().value());
        assertTrue(exOffice.getMessage().contains("Only HOUSE, APARTMENT, and ROOM are supported"));

        var commercialReq = new com.hs.listing.dto.request.CreateListingRequest(
                null, null, com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT,
                "Commercial test", "Commercial test description",
                com.hs.listing.model.constant.ListingCategory.COMMERCIAL_SPACE,
                java.time.LocalDate.now(), java.math.BigDecimal.valueOf(50),
                null, null,
                pricing, null, null, null, null, null, null, null, null, null,
                addressSource, java.util.List.of(), java.util.List.of(), java.util.List.of());

        AppException exComm = assertThrows(AppException.class, () -> service.upsert("owner-1", commercialReq));
        assertEquals(400, exComm.getStatusCode().value());
        assertTrue(exComm.getMessage().contains("Only HOUSE, APARTMENT, and ROOM are supported"));
    }

    @Test
    void verifyNoRentalModeOrSubtypeInRequestAndResponse() {
        assertFalse(hasDeclaredField(com.hs.listing.dto.request.CreateListingRequest.class, "rentalMode"));
        assertFalse(hasDeclaredField(com.hs.listing.dto.request.CreateListingRequest.class, "subtype"));
        assertFalse(hasDeclaredField(com.hs.listing.dto.response.ListingDetailResponse.class, "rentalMode"));
        assertFalse(hasDeclaredField(com.hs.listing.dto.response.ListingDetailResponse.class, "subtype"));
        assertFalse(hasDeclaredField(com.hs.listing.model.Listing.class, "rentalMode"));
        assertFalse(hasDeclaredField(com.hs.listing.model.Listing.class, "subtype"));
    }

    @Test
    void listingChargesRemainIndependentOfIncompleteBranchDefaults() {
        var branchRepo = mock(PropertyBranchRepository.class);
        var listingRepo = mock(ListingRepository.class);
        var addressRepo = mock(ListingAddressRepository.class);
        var storageRepo = mock(StorageObjectRepository.class);
        var amenityRepo = mock(AmenityRepository.class);
        var furnishingRepo = mock(FurnishingItemRepository.class);
        var statusService = mock(ListingStatusService.class);

        ListingService service = new ListingService(listingRepo, addressRepo, storageRepo, mock(com.hs.storage.service.StorageService.class), amenityRepo, furnishingRepo, statusService, branchRepo);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        String branchId = "branch-incomplete";
        com.hs.listing.model.PropertyBranch branch = com.hs.listing.model.PropertyBranch.builder()
                .id(branchId)
                .ownerId("owner-1")
                .name("Chi nhánh Thiếu Phí")
                .category(com.hs.listing.model.constant.ListingCategory.ROOM)
                .defaultCharges(java.util.List.of(
                        com.hs.listing.model.BranchCharge.builder().chargeType(com.hs.listing.model.constant.ListingEnums.ChargeType.ELECTRICITY).billingMethod(com.hs.listing.model.constant.ListingEnums.BillingMethod.PER_KWH).build()
                ))
                .build();
        branch.setActive(true);
        var branchAddress=new com.hs.listing.model.BranchAddress();branchAddress.setRefId("vm:branch");branchAddress.setDisplay("Branch address");
        branch.setAddress(branchAddress);

        when(branchRepo.findByIdAndOwnerIdAndActiveTrue(branchId, "owner-1")).thenReturn(java.util.Optional.of(branch));
        when(branchRepo.findByIdAndActiveTrue(branchId)).thenReturn(java.util.Optional.of(branch));

        var pricing = new com.hs.listing.dto.request.ListingPricingRequest(
                java.math.BigDecimal.valueOf(5000000), "VND", com.hs.listing.model.constant.PriceUnit.MONTH,
                false, com.hs.listing.model.constant.DepositType.FIXED_AMOUNT,
                java.math.BigDecimal.valueOf(5000000), null,
                com.hs.listing.model.constant.PaymentCycle.MONTHLY, 12, false);

        var address = new com.hs.listing.dto.request.ListingAddressRequest("vm:test", null);
        var addressSource = new com.hs.listing.dto.request.ListingAddressSourceRequest(
                com.hs.listing.model.constant.ListingEnums.AddressSourceType.NEW,
                null, address);

        var roomDetail = new com.hs.listing.dto.request.RoomDetailRequest(
                "R101", 1, com.hs.listing.model.constant.ListingEnums.RestroomType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.KitchenType.PRIVATE, true,
                com.hs.listing.model.constant.ListingEnums.BalconyType.PRIVATE, false,
                com.hs.listing.model.constant.FurnishingStatus.UNFURNISHED,
                com.hs.listing.model.constant.ListingEnums.AccessType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.AccessHoursType.FLEXIBLE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                2, 2, com.hs.listing.model.constant.ListingEnums.ParkingPolicy.FREE);

        var mediaReq = new com.hs.listing.dto.request.ListingMediaRequest(
                "storage-1", com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE, 0, true);
        var storageObj = com.hs.storage.model.StorageObject.builder()
                .id("storage-1")
                .ownerId("owner-1")
                .status(com.hs.storage.model.constant.StorageStatus.READY)
                .purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE)
                .contentType("image/jpeg")
                .objectKey("listings/test.jpg")
                .build();
        when(storageRepo.findById("storage-1")).thenReturn(java.util.Optional.of(storageObj));

        var req = new com.hs.listing.dto.request.CreateListingRequest(
                null, branchId, com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT,
                "Room test", "Room test description",
                com.hs.listing.model.constant.ListingCategory.ROOM,
                java.time.LocalDate.now(), java.math.BigDecimal.valueOf(25),
                null, null,
                pricing, null, null, null, null, roomDetail, null, null, null,
                java.util.List.of(new com.hs.listing.dto.request.ListingChargeRequest(
                        com.hs.listing.model.constant.ListingEnums.ChargeType.ELECTRICITY,
                        com.hs.listing.model.constant.ListingEnums.BillingMethod.PER_KWH,
                        java.math.BigDecimal.valueOf(4000), "VND", "kWh", false, null, null, 1)),
                addressSource, java.util.List.of(mediaReq), java.util.List.of(), java.util.List.of());

        var listing = com.hs.listing.model.Listing.builder().branchId(branchId)
                .charges(new java.util.ArrayList<>()).build();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "attachCharges", listing, req);
        assertEquals(1, listing.getCharges().size());
        assertEquals(java.math.BigDecimal.valueOf(4000), listing.getCharges().getFirst().getAmount());
        assertEquals(com.hs.listing.model.constant.ListingEnums.BillingMethod.PER_KWH,
                listing.getCharges().getFirst().getBillingMethod());
    }

    @Test
    void testUpsert_rejectsAvailableFromInPast() {
        ListingService service = new ListingService(mock(ListingRepository.class), mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        var pricing = new com.hs.listing.dto.request.ListingPricingRequest(
                java.math.BigDecimal.valueOf(3500000), "VND",
                com.hs.listing.model.constant.PriceUnit.MONTH, false,
                com.hs.listing.model.constant.DepositType.NONE, null, null,
                com.hs.listing.model.constant.PaymentCycle.MONTHLY, 6, false);

        var addressSource = new com.hs.listing.dto.request.ListingAddressSourceRequest(
                com.hs.listing.model.constant.ListingEnums.AddressSourceType.NEW, null, null);

        var roomDetail = new com.hs.listing.dto.request.RoomDetailRequest(
                "R101", 1, com.hs.listing.model.constant.ListingEnums.RestroomType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.KitchenType.PRIVATE, true,
                com.hs.listing.model.constant.ListingEnums.BalconyType.PRIVATE, false,
                com.hs.listing.model.constant.FurnishingStatus.UNFURNISHED,
                com.hs.listing.model.constant.ListingEnums.AccessType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.AccessHoursType.FLEXIBLE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                2, 2, com.hs.listing.model.constant.ListingEnums.ParkingPolicy.FREE);

        var pastReq = new com.hs.listing.dto.request.CreateListingRequest(
                null, null, com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT,
                "Room past test", "Room test description",
                com.hs.listing.model.constant.ListingCategory.ROOM,
                java.time.LocalDate.now().minusDays(1), java.math.BigDecimal.valueOf(25),
                null, null,
                pricing, null, null, null, null, roomDetail, null, null, null, null,
                addressSource, java.util.List.of(), java.util.List.of(), java.util.List.of());

        AppException ex = assertThrows(AppException.class, () -> service.upsert("owner-1", pastReq));
        assertEquals(422, ex.getStatusCode().value());
        assertTrue(ex.getMessage().contains("CANNOT_BE_IN_PAST"));
    }

    @Test
    void upsert_duplicateListing_copiesMediaAndCreatesNewIndependentListing() {
        var listingRepo = mock(ListingRepository.class);
        var addressRepo = mock(ListingAddressRepository.class);
        var storageRepo = mock(StorageObjectRepository.class);
        var storageService = mock(com.hs.storage.service.StorageService.class);
        var amenityRepo = mock(AmenityRepository.class);
        var furnishingRepo = mock(FurnishingItemRepository.class);
        var statusService = mock(ListingStatusService.class);
        var branchRepo = mock(PropertyBranchRepository.class);

        ListingService service = new ListingService(listingRepo, addressRepo, storageRepo, storageService,
                amenityRepo, furnishingRepo, statusService, branchRepo);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        // Source listing with 2 photos and 1 video
        String sourceId = "source-listing-1";
        com.hs.listing.model.Listing sourceListing = new com.hs.listing.model.Listing();
        sourceListing.setId(sourceId);
        sourceListing.setOwnerId("owner-1");
        sourceListing.setStatus(com.hs.listing.model.constant.ListingStatus.PUBLISHED);

        var srcStorageImg1 = com.hs.storage.model.StorageObject.builder()
                .id("storage-img-1").ownerId("owner-1").status(com.hs.storage.model.constant.StorageStatus.READY)
                .purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE).contentType("image/jpeg")
                .objectKey("listing_image/owner-1/img-1.jpg").build();
        srcStorageImg1.setActive(true);

        var srcStorageImg2 = com.hs.storage.model.StorageObject.builder()
                .id("storage-img-2").ownerId("owner-1").status(com.hs.storage.model.constant.StorageStatus.READY)
                .purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE).contentType("image/jpeg")
                .objectKey("listing_image/owner-1/img-2.jpg").build();
        srcStorageImg2.setActive(true);

        var srcStorageVid = com.hs.storage.model.StorageObject.builder()
                .id("storage-vid-1").ownerId("owner-1").status(com.hs.storage.model.constant.StorageStatus.READY)
                .purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_VIDEO).contentType("video/mp4")
                .objectKey("listing_video/owner-1/vid-1.mp4").build();
        srcStorageVid.setActive(true);

        var media1 = new com.hs.listing.model.ListingMedia();
        media1.setId("media-1"); media1.setStorageObject(srcStorageImg1); media1.setMediaType(com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE);
        var media2 = new com.hs.listing.model.ListingMedia();
        media2.setId("media-2"); media2.setStorageObject(srcStorageImg2); media2.setMediaType(com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE);
        var mediaVid = new com.hs.listing.model.ListingMedia();
        mediaVid.setId("media-vid"); mediaVid.setStorageObject(srcStorageVid); mediaVid.setMediaType(com.hs.listing.model.constant.ListingEnums.MediaType.VIDEO);

        sourceListing.getMedia().addAll(java.util.List.of(media1, media2, mediaVid));
        when(listingRepo.findByIdAndActiveTrue(sourceId)).thenReturn(java.util.Optional.of(sourceListing));

        // Mock copying for media-1 and media-vid (dropping media-2)
        var copiedStorageImg1 = com.hs.storage.model.StorageObject.builder()
                .id("copied-storage-img-1").ownerId("owner-1").status(com.hs.storage.model.constant.StorageStatus.READY)
                .purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE).contentType("image/jpeg")
                .objectKey("listing_image/owner-1/copied-img-1.jpg").build();
        copiedStorageImg1.setActive(true);

        var copiedStorageVid = com.hs.storage.model.StorageObject.builder()
                .id("copied-storage-vid").ownerId("owner-1").status(com.hs.storage.model.constant.StorageStatus.READY)
                .purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_VIDEO).contentType("video/mp4")
                .objectKey("listing_video/owner-1/copied-vid.mp4").build();
        copiedStorageVid.setActive(true);

        // Also 1 newly uploaded photo
        var newUploadedImg = com.hs.storage.model.StorageObject.builder()
                .id("new-upload-storage").ownerId("owner-1").status(com.hs.storage.model.constant.StorageStatus.READY)
                .purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE).contentType("image/jpeg")
                .objectKey("listing_image/owner-1/new.jpg").build();
        newUploadedImg.setActive(true);

        when(storageService.copyObject(eq("storage-img-1"), eq("owner-1"), eq("LISTING"), any(), eq(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE)))
                .thenReturn(new com.hs.storage.dto.response.StorageObjectResponse("copied-storage-img-1", "img-1.jpg", "image/jpeg", 100L, null, "jpg", "owner-1", "LISTING", null, com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE, null, com.hs.storage.model.constant.StorageStatus.READY, null, null));
        when(storageRepo.findById("copied-storage-img-1")).thenReturn(java.util.Optional.of(copiedStorageImg1));

        when(storageService.copyObject(eq("storage-vid-1"), eq("owner-1"), eq("LISTING"), any(), eq(com.hs.storage.model.constant.StoragePurpose.LISTING_VIDEO)))
                .thenReturn(new com.hs.storage.dto.response.StorageObjectResponse("copied-storage-vid", "vid.mp4", "video/mp4", 500L, null, "mp4", "owner-1", "LISTING", null, com.hs.storage.model.constant.StoragePurpose.LISTING_VIDEO, null, com.hs.storage.model.constant.StorageStatus.READY, null, null));
        when(storageRepo.findById("copied-storage-vid")).thenReturn(java.util.Optional.of(copiedStorageVid));

        when(storageRepo.findById("new-upload-storage")).thenReturn(java.util.Optional.of(newUploadedImg));

        when(listingRepo.save(any(com.hs.listing.model.Listing.class))).thenAnswer(invocation -> {
            com.hs.listing.model.Listing saved = invocation.getArgument(0);
            saved.setId("new-listing-999");
            return saved;
        });

        var pricing = new com.hs.listing.dto.request.ListingPricingRequest(
                java.math.BigDecimal.valueOf(4000000), "VND", com.hs.listing.model.constant.PriceUnit.MONTH,
                false, com.hs.listing.model.constant.DepositType.FIXED_AMOUNT,
                java.math.BigDecimal.valueOf(4000000), null,
                com.hs.listing.model.constant.PaymentCycle.MONTHLY, 12, false);

        var addressSource = new com.hs.listing.dto.request.ListingAddressSourceRequest(
                com.hs.listing.model.constant.ListingEnums.AddressSourceType.NEW,
                null, new com.hs.listing.dto.request.ListingAddressRequest("vm:test", null));

        var roomDetail = new com.hs.listing.dto.request.RoomDetailRequest(
                "R202", 2, com.hs.listing.model.constant.ListingEnums.RestroomType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.KitchenType.PRIVATE, true,
                com.hs.listing.model.constant.ListingEnums.BalconyType.PRIVATE, false,
                com.hs.listing.model.constant.FurnishingStatus.UNFURNISHED,
                com.hs.listing.model.constant.ListingEnums.AccessType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.AccessHoursType.FLEXIBLE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                2, 2, com.hs.listing.model.constant.ListingEnums.ParkingPolicy.FREE);

        // Duplicate request: Keep media1 (photo), Keep mediaVid (video), Add new upload, omit media2
        var mediaReq1 = new com.hs.listing.dto.request.ListingMediaRequest(null, "media-1", com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE, 0, true);
        var mediaReq2 = new com.hs.listing.dto.request.ListingMediaRequest(null, "media-vid", com.hs.listing.model.constant.ListingEnums.MediaType.VIDEO, 1, false);
        var mediaReq3 = new com.hs.listing.dto.request.ListingMediaRequest("new-upload-storage", null, com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE, 2, false);

        var duplicateReq = new com.hs.listing.dto.request.CreateListingRequest(
                null, sourceId, null, com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT,
                "Bản sao của phòng R101", "Mô tả bản sao phòng",
                com.hs.listing.model.constant.ListingCategory.ROOM,
                java.time.LocalDate.now(), java.math.BigDecimal.valueOf(25),
                null, null,
                pricing, null, null, null, null, roomDetail, null, null, null, null,
                addressSource, java.util.List.of(mediaReq1, mediaReq2, mediaReq3), java.util.List.of(), java.util.List.of());

        var response = service.upsert("owner-1", duplicateReq);

        assertNotNull(response);
        assertEquals("new-listing-999", response.id());

        // Verify independent storage objects: source still has 3 media items, new listing has 3 media items
        assertEquals(3, sourceListing.getMedia().size());
        assertEquals("storage-img-1", sourceListing.getMedia().get(0).getStorageObject().getId());

        // Verify copyObject was called for the 2 copied media items
        verify(storageService).copyObject(eq("storage-img-1"), eq("owner-1"), eq("LISTING"), any(), eq(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE));
        verify(storageService).copyObject(eq("storage-vid-1"), eq("owner-1"), eq("LISTING"), any(), eq(com.hs.storage.model.constant.StoragePurpose.LISTING_VIDEO));
        verify(storageService, never()).copyObject(eq("storage-img-2"), any(), any(), any(), any());
    }

    @Test
    void upsert_duplicateListing_forbiddenWhenSourceBelongsToAnotherOwner() {
        var listingRepo = mock(ListingRepository.class);
        ListingService service = new ListingService(listingRepo, mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        com.hs.listing.model.Listing foreignListing = new com.hs.listing.model.Listing();
        foreignListing.setId("source-foreign");
        foreignListing.setOwnerId("owner-other");
        when(listingRepo.findByIdAndActiveTrue("source-foreign")).thenReturn(java.util.Optional.of(foreignListing));

        var req = createDummyRequest("source-foreign", null);
        AppException ex = assertThrows(AppException.class, () -> service.upsert("owner-1", req));
        assertEquals(403, ex.getStatusCode().value());
        assertTrue(ex.getMessage().contains("Bạn không có quyền"));
    }

    @Test
    void upsert_duplicateListing_forbiddenWhenSourceIsViolation() {
        var listingRepo = mock(ListingRepository.class);
        ListingService service = new ListingService(listingRepo, mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        com.hs.listing.model.Listing violationListing = new com.hs.listing.model.Listing();
        violationListing.setId("source-violation");
        violationListing.setOwnerId("owner-1");
        violationListing.setStatus(com.hs.listing.model.constant.ListingStatus.VIOLATION);
        when(listingRepo.findByIdAndActiveTrue("source-violation")).thenReturn(java.util.Optional.of(violationListing));

        var req = createDummyRequest("source-violation", null);
        AppException ex = assertThrows(AppException.class, () -> service.upsert("owner-1", req));
        assertEquals(com.hs.listing.advice.ListingErrorCode.LISTING_LOCKED_BY_VIOLATION.getCode(), ex.getCode());
    }

    @Test
    void upsert_duplicateListing_rejectsWhenIdIsSpecified() {
        ListingService service = new ListingService(mock(ListingRepository.class), mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        var req = createDummyRequest("source-1", "cannot-have-id-in-duplicate");
        AppException ex = assertThrows(AppException.class, () -> service.upsert("owner-1", req));
        assertEquals(400, ex.getStatusCode().value());
    }

    @Test
    void upsert_duplicateListing_rejectsForeignSourceMedia() {
        var listingRepo = mock(ListingRepository.class);
        ListingService service = new ListingService(listingRepo, mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        com.hs.listing.model.Listing sourceListing = new com.hs.listing.model.Listing();
        sourceListing.setId("source-1");
        sourceListing.setOwnerId("owner-1");
        sourceListing.setStatus(com.hs.listing.model.constant.ListingStatus.DRAFT);
        when(listingRepo.findByIdAndActiveTrue("source-1")).thenReturn(java.util.Optional.of(sourceListing));

        var pricing = new com.hs.listing.dto.request.ListingPricingRequest(
                java.math.BigDecimal.valueOf(4000000), "VND", com.hs.listing.model.constant.PriceUnit.MONTH,
                false, com.hs.listing.model.constant.DepositType.FIXED_AMOUNT,
                java.math.BigDecimal.valueOf(4000000), null,
                com.hs.listing.model.constant.PaymentCycle.MONTHLY, 12, false);

        var addressSource = new com.hs.listing.dto.request.ListingAddressSourceRequest(
                com.hs.listing.model.constant.ListingEnums.AddressSourceType.NEW,
                null, new com.hs.listing.dto.request.ListingAddressRequest("vm:test", null));

        var roomDetail = new com.hs.listing.dto.request.RoomDetailRequest(
                "R202", 2, com.hs.listing.model.constant.ListingEnums.RestroomType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.KitchenType.PRIVATE, true,
                com.hs.listing.model.constant.ListingEnums.BalconyType.PRIVATE, false,
                com.hs.listing.model.constant.FurnishingStatus.UNFURNISHED,
                com.hs.listing.model.constant.ListingEnums.AccessType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.AccessHoursType.FLEXIBLE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                2, 2, com.hs.listing.model.constant.ListingEnums.ParkingPolicy.FREE);

        // media references "media-non-existent"
        var mediaReq = new com.hs.listing.dto.request.ListingMediaRequest(null, "media-non-existent", com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE, 0, true);

        var req = new com.hs.listing.dto.request.CreateListingRequest(
                null, "source-1", null, com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT,
                "Title", "Description of property listing",
                com.hs.listing.model.constant.ListingCategory.ROOM,
                java.time.LocalDate.now(), java.math.BigDecimal.valueOf(25),
                null, null,
                pricing, null, null, null, null, roomDetail, null, null, null, null,
                addressSource, java.util.List.of(mediaReq), java.util.List.of(), java.util.List.of());

        AppException ex = assertThrows(AppException.class, () -> service.upsert("owner-1", req));
        assertEquals(400, ex.getStatusCode().value());
        assertTrue(ex.getMessage().contains("Source media does not belong to the source listing"));
    }

    @Test
    void upsert_duplicateListing_s3CleanupOnError() {
        var listingRepo = mock(ListingRepository.class);
        var storageRepo = mock(StorageObjectRepository.class);
        var storageService = mock(com.hs.storage.service.StorageService.class);
        ListingService service = new ListingService(listingRepo, mock(ListingAddressRepository.class),
                storageRepo, storageService,
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        com.hs.listing.model.Listing sourceListing = new com.hs.listing.model.Listing();
        sourceListing.setId("source-cleanup");
        sourceListing.setOwnerId("owner-1");
        sourceListing.setStatus(com.hs.listing.model.constant.ListingStatus.DRAFT);

        var srcStorage1 = com.hs.storage.model.StorageObject.builder().id("st-1").ownerId("owner-1")
                .status(com.hs.storage.model.constant.StorageStatus.READY).purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE)
                .contentType("image/jpeg").objectKey("listing_image/owner-1/st1.jpg").build();
        srcStorage1.setActive(true);

        var srcStorage2 = com.hs.storage.model.StorageObject.builder().id("st-2").ownerId("owner-1")
                .status(com.hs.storage.model.constant.StorageStatus.READY).purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE)
                .contentType("image/jpeg").objectKey("listing_image/owner-1/st2.jpg").build();
        srcStorage2.setActive(true);

        var m1 = new com.hs.listing.model.ListingMedia(); m1.setId("m-1"); m1.setStorageObject(srcStorage1); m1.setMediaType(com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE);
        var m2 = new com.hs.listing.model.ListingMedia(); m2.setId("m-2"); m2.setStorageObject(srcStorage2); m2.setMediaType(com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE);
        sourceListing.getMedia().addAll(java.util.List.of(m1, m2));
        when(listingRepo.findByIdAndActiveTrue("source-cleanup")).thenReturn(java.util.Optional.of(sourceListing));

        // First copy succeeds and returns S3 key "listing_image/owner-1/copied1.jpg"
        when(storageService.copyObject(eq("st-1"), eq("owner-1"), eq("LISTING"), any(), eq(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE)))
                .thenReturn(new com.hs.storage.dto.response.StorageObjectResponse("copied-1", "f1.jpg", "image/jpeg", 100L, null, "jpg", "owner-1", "LISTING", null, com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE, null, com.hs.storage.model.constant.StorageStatus.READY, null, null));
        var copiedStorage1 = com.hs.storage.model.StorageObject.builder().id("copied-1").ownerId("owner-1")
                .status(com.hs.storage.model.constant.StorageStatus.READY).purpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE)
                .contentType("image/jpeg").objectKey("listing_image/owner-1/copied1.jpg").build();
        copiedStorage1.setActive(true);
        when(storageRepo.findById("copied-1")).thenReturn(java.util.Optional.of(copiedStorage1));

        // Second copy fails
        when(storageService.copyObject(eq("st-2"), eq("owner-1"), eq("LISTING"), any(), eq(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE)))
                .thenThrow(new AppException(502, "S3 error", org.springframework.http.HttpStatus.BAD_GATEWAY));

        var pricing = new com.hs.listing.dto.request.ListingPricingRequest(
                java.math.BigDecimal.valueOf(4000000), "VND", com.hs.listing.model.constant.PriceUnit.MONTH,
                false, com.hs.listing.model.constant.DepositType.FIXED_AMOUNT,
                java.math.BigDecimal.valueOf(4000000), null,
                com.hs.listing.model.constant.PaymentCycle.MONTHLY, 12, false);

        var addressSource = new com.hs.listing.dto.request.ListingAddressSourceRequest(
                com.hs.listing.model.constant.ListingEnums.AddressSourceType.NEW,
                null, new com.hs.listing.dto.request.ListingAddressRequest("vm:test", null));

        var roomDetail = new com.hs.listing.dto.request.RoomDetailRequest(
                "R202", 2, com.hs.listing.model.constant.ListingEnums.RestroomType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.KitchenType.PRIVATE, true,
                com.hs.listing.model.constant.ListingEnums.BalconyType.PRIVATE, false,
                com.hs.listing.model.constant.FurnishingStatus.UNFURNISHED,
                com.hs.listing.model.constant.ListingEnums.AccessType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.AccessHoursType.FLEXIBLE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                2, 2, com.hs.listing.model.constant.ListingEnums.ParkingPolicy.FREE);

        var req = new com.hs.listing.dto.request.CreateListingRequest(
                null, "source-cleanup", null, com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT,
                "Title", "Description of property listing",
                com.hs.listing.model.constant.ListingCategory.ROOM,
                java.time.LocalDate.now(), java.math.BigDecimal.valueOf(25),
                null, null,
                pricing, null, null, null, null, roomDetail, null, null, null, null,
                addressSource, java.util.List.of(
                        new com.hs.listing.dto.request.ListingMediaRequest(null, "m-1", com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE, 0, true),
                        new com.hs.listing.dto.request.ListingMediaRequest(null, "m-2", com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE, 1, false)),
                java.util.List.of(), java.util.List.of());

        assertThrows(AppException.class, () -> service.upsert("owner-1", req));

        // Verify cleanup called for the first copied S3 key!
        verify(storageService).deleteS3ObjectDirect("listing_image/owner-1/copied1.jpg");
    }

    @Test
    void rejectsRoomWithoutCodeEvenForDraft() {
        ListingService service = new ListingService(mock(ListingRepository.class), mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        for (String roomCode : new String[] { "", "   " }) {
            AppException ex = assertThrows(AppException.class,
                    () -> service.upsert("owner-1", createDummyRequest(null, null, roomCode)));
            assertEquals(422, ex.getStatusCode().value());
            assertTrue(ex.getMessage().contains("roomDetail.roomCode"));
        }
        AppException missing = assertThrows(AppException.class,
                () -> service.upsert("owner-1", createDummyRequest(null, null, null)));
        assertEquals(422, missing.getStatusCode().value());
    }

    @Test
    void rejectsUpsertWhenListingIsRentedForSaveDraft() {
        var listingRepo = mock(ListingRepository.class);
        var statusService = mock(ListingStatusService.class);
        var storageService = mock(com.hs.storage.service.StorageService.class);
        ListingService service = new ListingService(listingRepo, mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), storageService,
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                statusService, mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        com.hs.listing.model.Listing rentedListing = new com.hs.listing.model.Listing();
        rentedListing.setId("listing-rented-1");
        rentedListing.setOwnerId("owner-1");
        rentedListing.setStatus(com.hs.listing.model.constant.ListingStatus.RENTED);
        rentedListing.setTitle("Phòng trọ cao cấp");
        rentedListing.setDescription("Mô tả phòng");

        when(listingRepo.findByIdForUpdate("listing-rented-1")).thenReturn(java.util.Optional.of(rentedListing));

        var req = createDummyRequest(null, "listing-rented-1");
        AppException ex = assertThrows(AppException.class, () -> service.upsert("owner-1", req));
        assertEquals(com.hs.listing.advice.ListingErrorCode.LISTING_HAS_ACTIVE_CONTRACT.getCode(), ex.getCode());
        assertEquals(409, ex.getStatusCode().value());

        // Verify side effects were prevented
        verify(listingRepo, never()).flush();
        verify(listingRepo, never()).save(any());
        verify(statusService, never()).applySubmission(any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = com.hs.listing.model.constant.ListingStatus.class,
            names = {"RESERVED", "RENTED", "HIDDEN", "EXPIRED", "PUBLISHED"})
    void stagedContentChangesPreserveTheStatusAtDecision(com.hs.listing.model.constant.ListingStatus finalStatus) {
        var listingRepo = mock(ListingRepository.class);
        var statusService = new ListingStatusService(listingRepo,mock(ListingStatusHistoryRepository.class),mock(ViewingAppointmentService.class),30);
        ReflectionTestUtils.setField(statusService, "favorites", mock(ListingFavoriteRepository.class));
        var storage = mock(StorageObjectRepository.class);
        ListingService service = new ListingService(listingRepo, mock(ListingAddressRepository.class),
                storage, mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                statusService, mock(PropertyBranchRepository.class), mock(ListingPolicyService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "mapper", new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        var snapshotService = mock(RentalRequestService.class);
        when(snapshotService.buildListingSnapshotJson(any())).thenReturn("{\"listingId\":\"listing-rented-1\"}");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "listingSnapshots", snapshotService);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "notifications",
                new com.hs.listing.notification.ListingNotificationWriter(mock(com.hs.listing.notification.ListingNotificationOutboxRepository.class), "test.notifications"));

        var listing = new com.hs.listing.model.Listing();
        listing.setId("listing-rented-1");
        listing.setOwnerId("owner-1");
        listing.setCategory(com.hs.listing.model.constant.ListingCategory.ROOM);
        listing.setStatus(finalStatus);
        listing.setTitle("Bản đã duyệt");
        listing.setPublishedAt(java.time.Instant.now().minusSeconds(86400));
        listing.setExpiresAt(java.time.Instant.now().plusSeconds(86400));
        listing.setMinimumLeaseMonths(6);
        var originalRoom=new com.hs.listing.model.ListingRoomDetail();originalRoom.setRoomCode("R101");listing.setRoomDetail(originalRoom);
        var media = new com.hs.storage.model.StorageObject();
        media.setId("st-dummy");
        media.setOwnerId("owner-1");
        media.setStatus(com.hs.storage.model.constant.StorageStatus.READY);
        media.setActive(true);
        media.setPurpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE);
        media.setContentType("image/jpeg");
        when(storage.findById("st-dummy")).thenReturn(java.util.Optional.of(media));

        when(listingRepo.findByIdForUpdate("listing-rented-1")).thenReturn(java.util.Optional.of(listing));
        when(listingRepo.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        var reviewReq = createDummyRequest(null, "listing-rented-1", "R202", com.hs.listing.model.constant.ListingSubmissionAction.SUBMIT_FOR_REVIEW);
        var submitted = service.upsert("owner-1", reviewReq);
        assertNotNull(submitted.pendingEditId());
        assertEquals(com.hs.listing.model.constant.ListingStatus.PENDING_REVIEW,submitted.status());
        assertEquals(finalStatus,submitted.operationalStatus());
        assertEquals("Bản đã duyệt", listing.getTitle());
        assertEquals(6, listing.getMinimumLeaseMonths());
        assertEquals("R101",listing.getRoomDetail().getRoomCode());
        verify(listingRepo, never()).flush();
        var preview = service.reviewContent(listing, service.pendingEdit(listing));
        assertNotSame(listing, preview.listing());
        assertEquals(reviewReq.title(), preview.listing().getTitle());
        assertEquals("R202", preview.listing().getRoomDetail().getRoomCode());
        assertEquals(com.hs.listing.model.constant.ListingStatus.PENDING_REVIEW, preview.listing().getStatus());
        assertEquals(finalStatus, preview.listing().getOperationalStatus());
        assertEquals(reviewReq.pricing().minimumLeaseMonths(), preview.listing().getMinimumLeaseMonths());
        assertEquals("Bản đã duyệt", listing.getTitle()); assertEquals("R101", listing.getRoomDetail().getRoomCode());
        assertEquals(6, listing.getMinimumLeaseMonths());
        verify(listingRepo, times(2)).save(listing); verify(listingRepo, never()).flush();
        assertThrows(AppException.class, () -> service.decideEdit("admin", listing.getId(), "old-version", true, null));
        service.decideEdit("admin", listing.getId(), submitted.pendingEditId(), true, null);
        assertEquals(finalStatus == com.hs.listing.model.constant.ListingStatus.EXPIRED
                ? com.hs.listing.model.constant.ListingStatus.PUBLISHED : finalStatus, listing.getStatus());
        assertEquals(reviewReq.title(), listing.getTitle());
        assertEquals("R202",listing.getRoomDetail().getRoomCode());
        assertEquals(submitted.pendingEditId(), listing.getApprovedEditId());
        assertEquals("{\"listingId\":\"listing-rented-1\"}", listing.getApprovedContractSnapshot());
        assertNull(listing.getPendingEditId());
        assertNull(listing.getReviewOperationalStatus()); assertNull(listing.getReviewOriginStatus());
    }

    @Test
    void rejectsUpsertWhenListingIsRentedExternally() {
        var listingRepo = mock(ListingRepository.class);
        var statusService = mock(ListingStatusService.class);
        ListingService service = new ListingService(listingRepo, mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                statusService, mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        com.hs.listing.model.Listing rentedListing = new com.hs.listing.model.Listing();
        rentedListing.setId("listing-rented-ext-1");
        rentedListing.setOwnerId("owner-1");
        rentedListing.setStatus(com.hs.listing.model.constant.ListingStatus.RENTED_EXTERNALLY);

        when(listingRepo.findByIdForUpdate("listing-rented-ext-1")).thenReturn(java.util.Optional.of(rentedListing));

        var draftReq = createDummyRequest(null, "listing-rented-ext-1", "R202");

        AppException ex = assertThrows(AppException.class, () -> service.upsert("owner-1", draftReq));
        assertEquals(com.hs.listing.advice.ListingErrorCode.LISTING_RENTED_EXTERNALLY.getCode(), ex.getCode());
        assertEquals(409, ex.getStatusCode().value());

        verify(listingRepo, never()).flush();
        verify(listingRepo, never()).save(any());
        verify(statusService, never()).applySubmission(any(), any(), any(), any());
    }

    @Test
    void rejectsUpdateByAdminWhenListingIsRented() {
        var listingRepo = mock(ListingRepository.class);
        ListingService service = new ListingService(listingRepo, mock(ListingAddressRepository.class),
                mock(StorageObjectRepository.class), mock(com.hs.storage.service.StorageService.class),
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                mock(ListingStatusService.class), mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        com.hs.listing.model.Listing rentedListing = new com.hs.listing.model.Listing();
        rentedListing.setId("listing-rented-1");
        rentedListing.setOwnerId("owner-1");
        rentedListing.setStatus(com.hs.listing.model.constant.ListingStatus.RENTED);

        when(listingRepo.findByIdForUpdate("listing-rented-1")).thenReturn(java.util.Optional.of(rentedListing));

        var req = createDummyRequest(null, "listing-rented-1");
        AppException ex = assertThrows(AppException.class, () -> service.updateByAdmin("admin-1", "listing-rented-1", req));
        assertEquals(com.hs.listing.advice.ListingErrorCode.LISTING_HAS_ACTIVE_CONTRACT.getCode(), ex.getCode());
        assertEquals(409, ex.getStatusCode().value());

        verify(listingRepo, never()).flush();
        verify(listingRepo, never()).save(any());
    }

    @Test
    void allowsDuplicatingFromRentedListing() {
        var listingRepo = mock(ListingRepository.class);
        var statusService = mock(ListingStatusService.class);
        var storageService = mock(com.hs.storage.service.StorageService.class);
        var storageObjRepo = mock(StorageObjectRepository.class);
        var addressRepo = mock(ListingAddressRepository.class);

        ListingService service = new ListingService(listingRepo, addressRepo,
                storageObjRepo, storageService,
                mock(AmenityRepository.class), mock(FurnishingItemRepository.class),
                statusService, mock(PropertyBranchRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "vietmap", mock(com.hs.common.location.VietmapService.class));

        com.hs.listing.model.Listing rentedListing = new com.hs.listing.model.Listing();
        rentedListing.setId("source-rented-1");
        rentedListing.setOwnerId("owner-1");
        rentedListing.setStatus(com.hs.listing.model.constant.ListingStatus.RENTED);
        rentedListing.setTitle("Phòng trọ đã cho thuê");

        com.hs.storage.model.StorageObject dummyObj = new com.hs.storage.model.StorageObject();
        dummyObj.setId("st-dummy");
        dummyObj.setOwnerId("owner-1");
        dummyObj.setStatus(com.hs.storage.model.constant.StorageStatus.READY);
        dummyObj.setActive(true);
        dummyObj.setPurpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE);
        dummyObj.setContentType("image/jpeg");
        dummyObj.setObjectKey("listings/dummy.jpg");
        when(storageObjRepo.findById("st-dummy")).thenReturn(java.util.Optional.of(dummyObj));

        when(listingRepo.findByIdAndActiveTrue("source-rented-1")).thenReturn(java.util.Optional.of(rentedListing));
        when(listingRepo.save(any())).thenAnswer(inv -> {
            com.hs.listing.model.Listing saved = inv.getArgument(0);
            saved.setId("new-duplicated-id");
            saved.setStatus(com.hs.listing.model.constant.ListingStatus.DRAFT);
            return saved;
        });

        // Request has duplicateSourceListingId = source-rented-1, id = null
        var duplicateReq = createDummyRequest("source-rented-1", null);
        var resp = service.upsert("owner-1", duplicateReq);

        assertNotNull(resp);
        assertEquals("new-duplicated-id", resp.id());
        // Verify source rented listing was NOT modified
        assertEquals(com.hs.listing.model.constant.ListingStatus.RENTED, rentedListing.getStatus());
        verify(listingRepo).save(any());
        verify(statusService).applySubmission(any(), eq(com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT), eq("owner-1"), any());
    }

    @ParameterizedTest
    @EnumSource(ListingSubmissionAction.class)
    void adminCreationUsesPersistedOwnerAndDoesNotClaimApproval(ListingSubmissionAction action) {
        var f = new NotificationFixture();
        var created = f.service.createByAdmin("admin", "persisted-owner", createDummyRequest(null, null, "R202", action));
        var row = f.event();
        assertEquals(created.id(), row.getListingId());
        var event = tools.jackson.databind.json.JsonMapper.builder().build().readTree(row.getPayload());
        assertEquals("LISTING_CREATED", event.get("eventType").asText());
        assertEquals("persisted-owner", event.get("recipients").get(0).asText());
        assertEquals(action == ListingSubmissionAction.SAVE_DRAFT ? ListingStatus.DRAFT : ListingStatus.PENDING_REVIEW, created.status());
        assertFalse(event.get("data").has("status"));
    }

    @ParameterizedTest
    @EnumSource(value = ListingStatus.class, names = {"DRAFT", "PENDING_REVIEW", "PUBLISHED", "RESERVED", "REJECTED", "HIDDEN", "EXPIRED", "VIOLATION"})
    void directAdminSavePreservesStateAndNotifiesThePersistedOwner(ListingStatus state) {
        var f = new NotificationFixture(); f.listing.setStatus(state);
        var changed = f.service.updateByAdmin("admin", "listing", createDummyRequest(null, "listing"));
        assertEquals(state, changed.status()); assertEquals("persisted-owner", f.listing.getOwnerId());
        var event = tools.jackson.databind.json.JsonMapper.builder().build().readTree(f.event().getPayload());
        assertEquals("LISTING_UPDATED", event.get("eventType").asText());
        assertEquals("persisted-owner", event.get("recipients").get(0).asText());
    }

    @Test
    void separateSuccessfulAdminSavesEachNotifyButSelfSavesDoNot() {
        var f = new NotificationFixture();
        var request = createDummyRequest(null, "listing");
        f.service.updateByAdmin("admin", "listing", request);
        f.service.updateByAdmin("admin", "listing", request);
        var rows = ArgumentCaptor.forClass(ListingNotificationOutbox.class);
        verify(f.outbox, times(2)).save(rows.capture());
        assertNotEquals(rows.getAllValues().getFirst().getEventId(), rows.getAllValues().getLast().getEventId());
        clearInvocations(f.outbox);
        f.service.updateByAdmin("persisted-owner", "listing", request);
        f.service.createByAdmin("persisted-owner", "persisted-owner", createDummyRequest(null, null));
        verifyNoInteractions(f.outbox);
    }

    @ParameterizedTest
    @CsvSource({"PUBLISHED,true,PUBLISHED", "PUBLISHED,false,REJECTED", "HIDDEN,true,HIDDEN", "HIDDEN,false,HIDDEN",
            "RESERVED,true,RESERVED", "RESERVED,false,RESERVED", "RENTED,true,RENTED", "RENTED,false,RENTED",
            "EXPIRED,true,EXPIRED", "EXPIRED,false,REJECTED",
            "VIOLATION,true,PUBLISHED", "VIOLATION,false,VIOLATION"})
    void editNotificationUsesTheExplicitDecisionAndExactEditVersion(ListingStatus initial, boolean approve, ListingStatus expected) {
        var f = new NotificationFixture(); f.listing.setStatus(initial);
        if (initial == ListingStatus.EXPIRED) f.listing.setExpiresAt(java.time.Instant.now().minusSeconds(10));
        var submitted = f.service.upsert("persisted-owner", createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SUBMIT_FOR_REVIEW));
        String editId = submitted.pendingEditId();
        assertNotNull(editId); assertEquals("Published content", f.listing.getTitle());
        verifyNoInteractions(f.outbox);
        assertThrows(AppException.class, () -> f.service.decideEdit("admin", "listing", "stale-version", approve, "reason"));
        verifyNoInteractions(f.outbox);
        f.service.decideEdit("admin", "listing", editId, approve, "reason");
        assertEquals(expected, f.listing.getStatus()); assertNull(f.listing.getPendingEditId());
        var event = tools.jackson.databind.json.JsonMapper.builder().build().readTree(f.event().getPayload());
        assertEquals(approve ? "LISTING_EDIT_APPROVED" : "LISTING_EDIT_REJECTED", event.get("eventType").asText());
        assertEquals(editId, event.get("data").get("editId").asText());
        assertEquals(approve ? "Title" : "Published content", event.get("data").get("listingTitle").asText());
        assertFalse(event.get("data").has("status")); assertFalse(event.get("data").has("reason"));
        assertThrows(AppException.class, () -> f.service.decideEdit("admin", "listing", editId, approve, "reason"));
        verify(f.outbox, times(1)).save(any());
    }

    @Test
    void editReplacementInvalidatesTheOldVersionAndOnlyTheCurrentDecisionNotifies() {
        var f = new NotificationFixture(); f.listing.setStatus(ListingStatus.HIDDEN);
        var request = createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SUBMIT_FOR_REVIEW);
        String first = f.service.upsert("persisted-owner", request).pendingEditId();
        String second = f.service.upsert("persisted-owner", request).pendingEditId();
        assertNotEquals(first, second);
        assertThrows(AppException.class, () -> f.service.decideEdit("admin", "listing", first, false, "reason"));
        verifyNoInteractions(f.outbox);
        f.service.decideEdit("admin", "listing", second, false, "reason");
        assertTrue(f.event().getPayload().contains(second)); assertFalse(f.event().getPayload().contains(first));
    }

    @Test
    void violationCorrectionIsPrivateReviewOnlyAndCannotBeClonedOrSelfPublished() {
        var f = new NotificationFixture();
        f.listing.setStatus(ListingStatus.VIOLATION);
        var deadline = f.listing.getExpiresAt();
        var request = createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SUBMIT_FOR_REVIEW);
        assertThrows(AppException.class, () -> f.service.upsert("another-owner", request));
        assertThrows(AppException.class, () -> f.service.upsert("persisted-owner", createDummyRequest(null, "listing")));
        var submitted = f.service.upsert("persisted-owner", request);
        assertEquals(ListingStatus.PENDING_REVIEW, submitted.status());
        assertEquals(ListingStatus.VIOLATION, submitted.operationalStatus());
        assertFalse(f.listing.visibleToVisitors());
        when(f.listings.findByIdAndActiveTrue("listing")).thenReturn(Optional.of(f.listing));
        assertThrows(AppException.class, () -> f.service.upsert("persisted-owner", createDummyRequest("listing", null)));
        f.service.decideEdit("persisted-owner", "listing", submitted.pendingEditId(), false, "Sai ảnh");
        assertEquals("Sai ảnh", f.listing.getStatusReason());
        assertEquals(ListingStatus.VIOLATION, f.listing.getStatus());
        assertTrue(f.event().getPayload().contains("LISTING_EDIT_REJECTED"));
        var retry = f.service.upsert("persisted-owner", request);
        f.service.decideEdit("admin", "listing", retry.pendingEditId(), true, null);
        assertTrue(f.listing.visibleToVisitors());
        assertEquals(deadline, f.listing.getExpiresAt());
    }

    @Test
    void ownerCreateSaveDuplicateAndSubmitRemainActorOnly() {
        var f = new NotificationFixture();
        f.service.upsert("persisted-owner", createDummyRequest(null, null));
        f.service.upsert("persisted-owner", createDummyRequest(null, "listing"));
        when(f.listings.findByIdAndActiveTrue("listing")).thenReturn(Optional.of(f.listing));
        f.service.upsert("persisted-owner", createDummyRequest("listing", null));
        f.service.upsert("persisted-owner", createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SUBMIT_FOR_REVIEW));
        verifyNoInteractions(f.outbox);
    }

    @Test
    void createsRoomLinkOnlyWhenRequestedAndAnOldDuplicateDoesNotCopyIt() {
        var f = new NotificationFixture();
        var links = mock(BranchRoomLinkService.class);
        ReflectionTestUtils.setField(f.service, "roomLinks", links);
        f.branch("new-branch");
        var request = createDummyRequest(null, null, "PublicCode", ListingSubmissionAction.SAVE_DRAFT,
                "new-branch", "layout-room");
        var created = f.service.upsert("persisted-owner", request);
        verify(links).linkNewListing(argThat(listing -> created.id().equals(listing.getId())
                && "new-branch".equals(listing.getBranchId())), eq("persisted-owner"), eq("layout-room"));
        clearInvocations(links);

        when(f.listings.findByIdAndActiveTrue("listing")).thenReturn(Optional.of(f.listing));
        f.service.upsert("persisted-owner", createDummyRequest("listing", null));
        f.service.upsert("persisted-owner", createDummyRequest(null, null));
        var invalid = createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SAVE_DRAFT,
                "new-branch", "layout-room");
        assertEquals(com.hs.listing.advice.ListingErrorCode.LISTING_ROOM_INVALID.getCode(),
                assertThrows(AppException.class, () -> f.service.upsert("persisted-owner", invalid)).getCode());
        verifyNoInteractions(links);
    }

    @Test
    void movingLegacyListingTakesBranchLocksBeforeAssigningItsSlug() {
        var f = new NotificationFixture();
        var links = mock(BranchRoomLinkService.class);
        ReflectionTestUtils.setField(f.service, "roomLinks", links);
        f.branch("new-branch");
        f.listing.setBranchId("old-branch");
        f.listing.setSlug(null);
        var request = createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SAVE_DRAFT,
                "new-branch", null);

        var result = f.service.upsert("persisted-owner", request);

        var ordered = inOrder(f.branches, links, f.listings);
        ordered.verify(f.branches).lockForListingWrite("new-branch");
        ordered.verify(links).dropLinkOutsideBranch("listing", "old-branch", "new-branch");
        ordered.verify(f.listings).existsBySlug(anyString());
        assertNotNull(result.slug());
        assertEquals(result.slug(), f.listing.getSlug());
    }

    @ParameterizedTest
    @CsvSource({"true,new-branch", "false,old-branch"})
    void onlyLiveBranchChangeRunsLinkCleanupDuringEditModeration(boolean approve, String expectedBranch) {
        var f = new NotificationFixture();
        var links = mock(BranchRoomLinkService.class);
        ReflectionTestUtils.setField(f.service, "roomLinks", links);
        f.branch("new-branch");
        f.listing.setBranchId("old-branch");
        f.listing.setStatus(ListingStatus.PUBLISHED);
        var request = createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SUBMIT_FOR_REVIEW,
                "new-branch", null);
        var pending = f.service.upsert("persisted-owner", request);
        assertEquals("old-branch", f.listing.getBranchId());
        verifyNoInteractions(links);
        verify(f.branches, never()).lockForListingWrite(anyString());
        when(f.branches.lockForListingWrite("new-branch")).thenReturn(Optional.of(true));
        f.service.decideEdit("admin", "listing", pending.pendingEditId(), approve, "Cần bổ sung");
        assertEquals(expectedBranch, f.listing.getBranchId());
        verify(f.branches, times(approve ? 1 : 0)).lockForListingWrite("new-branch");
        verify(links, times(approve ? 1 : 0)).dropLinkOutsideBranch("listing", "old-branch", "new-branch");
        verifyNoMoreInteractions(links);
    }

    @Test
    void approvingAnEditRejectsADestinationDeletedAfterBranchValidation() {
        var f = new NotificationFixture();
        var links = mock(BranchRoomLinkService.class);
        ReflectionTestUtils.setField(f.service, "roomLinks", links);
        f.branch("new-branch");
        f.listing.setBranchId("old-branch");
        f.listing.setStatus(ListingStatus.PUBLISHED);
        var request = createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SUBMIT_FOR_REVIEW,
                "new-branch", null);
        var pending = f.service.upsert("persisted-owner", request);
        when(f.branches.lockForListingWrite("new-branch")).thenReturn(Optional.of(false));

        var rejected = assertThrows(AppException.class,
                () -> f.service.decideEdit("admin", "listing", pending.pendingEditId(), true, null));
        assertEquals(400, rejected.getStatusCode().value());
        verifyNoInteractions(links);
    }

    @Test
    void contentFailuresNeverEnqueueASuccessNotification() {
        var f = new NotificationFixture(); f.listing.setStatus(ListingStatus.PUBLISHED);
        when(f.snapshots.buildListingSnapshotJson(any())).thenReturn(null);
        assertThrows(AppException.class, () -> f.service.updateByAdmin("admin", "listing", createDummyRequest(null, "listing")));
        verifyNoInteractions(f.outbox);
        f.listing.setApprovedEditId(null); f.listing.setStatus(ListingStatus.HIDDEN);
        String editId = f.service.upsert("persisted-owner", createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SUBMIT_FOR_REVIEW)).pendingEditId();
        assertThrows(AppException.class, () -> f.service.decideEdit("admin", "listing", editId, true, null));
        verifyNoInteractions(f.outbox);
        doThrow(new IllegalStateException("test address failure")).when(f.vietmap).apply(any(), anyString(), any());
        assertThrows(IllegalStateException.class, () -> f.service.createByAdmin("admin", "persisted-owner", createDummyRequest(null, null)));
        verifyNoInteractions(f.outbox);
    }

    @Test
    void publicApprovedEditNotifiesSavedListingUsersOnceAndPrivateEditsStaySilent() {
        var f = new NotificationFixture(); f.listing.setStatus(ListingStatus.PUBLISHED);
        when(f.favorites.findActiveUserIdsByListingId("listing")).thenReturn(List.of("fan", "persisted-owner", "admin"));
        String editId = f.service.upsert("persisted-owner", createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SUBMIT_FOR_REVIEW)).pendingEditId();
        verifyNoInteractions(f.favorites, f.outbox);
        f.service.decideEdit("admin", "listing", editId, true, null);
        var rows = ArgumentCaptor.forClass(ListingNotificationOutbox.class);
        verify(f.outbox, times(2)).save(rows.capture());
        var event = tools.jackson.databind.json.JsonMapper.builder().build().readTree(rows.getAllValues().getLast().getPayload());
        assertEquals("SAVED_LISTING_UPDATED", event.get("eventType").asText());
        assertEquals("fan", event.get("recipients").get(0).asText());
        assertEquals("Title", event.get("data").get("listingTitle").asText());
        assertThrows(AppException.class, () -> f.service.decideEdit("admin", "listing", editId, true, null));
        verify(f.outbox, times(2)).save(any());

        var hidden = new NotificationFixture(); hidden.listing.setStatus(ListingStatus.HIDDEN);
        String hiddenEdit = hidden.service.upsert("persisted-owner", createDummyRequest(null, "listing", "R202", ListingSubmissionAction.SUBMIT_FOR_REVIEW)).pendingEditId();
        hidden.service.decideEdit("admin", "listing", hiddenEdit, true, null);
        verifyNoInteractions(hidden.favorites);
    }

    @Test
    void directPublicAdminEditNotifiesSavedListingUsersButDraftDoesNot() {
        var f = new NotificationFixture(); f.listing.setStatus(ListingStatus.PUBLISHED);
        when(f.favorites.findActiveUserIdsByListingId("listing")).thenReturn(List.of("fan"));
        f.service.updateByAdmin("admin", "listing", createDummyRequest(null, "listing"));
        var rows = ArgumentCaptor.forClass(ListingNotificationOutbox.class);
        verify(f.outbox, times(2)).save(rows.capture());
        assertTrue(rows.getAllValues().getLast().getPayload().contains("SAVED_LISTING_UPDATED"));
        var draft = new NotificationFixture();
        draft.service.updateByAdmin("admin", "listing", createDummyRequest(null, "listing"));
        verifyNoInteractions(draft.favorites);
    }

    private static class NotificationFixture {
        final ListingRepository listings = mock(ListingRepository.class);
        final ListingNotificationOutboxRepository outbox = mock(ListingNotificationOutboxRepository.class);
        final RentalRequestService snapshots = mock(RentalRequestService.class);
        final ListingFavoriteRepository favorites = mock(ListingFavoriteRepository.class);
        final PropertyBranchRepository branches = mock(PropertyBranchRepository.class);
        final com.hs.common.location.VietmapService vietmap = mock(com.hs.common.location.VietmapService.class);
        final Listing listing = Listing.builder().id("listing").ownerId("persisted-owner").category(ListingCategory.ROOM)
                .status(ListingStatus.DRAFT).title("Published content").expiresAt(java.time.Instant.now().plusSeconds(86400)).build();
        final ListingService service;
        NotificationFixture() {
            var storage = mock(StorageObjectRepository.class);
            var object = new com.hs.storage.model.StorageObject(); object.setId("st-dummy"); object.setOwnerId("persisted-owner");
            object.setStatus(com.hs.storage.model.constant.StorageStatus.READY); object.setActive(true);
            object.setPurpose(com.hs.storage.model.constant.StoragePurpose.LISTING_IMAGE); object.setContentType("image/jpeg");
            when(storage.findById("st-dummy")).thenReturn(Optional.of(object));
            when(listings.findByIdForUpdate("listing")).thenReturn(Optional.of(listing));
            when(listings.save(any())).thenAnswer(call -> { Listing saved = call.getArgument(0); if (saved.getId() == null) saved.setId(java.util.UUID.randomUUID().toString()); return saved; });
            when(snapshots.buildListingSnapshotJson(any())).thenReturn("{\"listingId\":\"listing\"}");
            var notifications = new ListingNotificationWriter(outbox, "test.notifications");
            var statuses = new ListingStatusService(listings, mock(ListingStatusHistoryRepository.class), mock(ViewingAppointmentService.class), 30);
            ReflectionTestUtils.setField(statuses, "notifications", notifications);
            ReflectionTestUtils.setField(statuses, "favorites", favorites);
            service = new ListingService(listings, mock(ListingAddressRepository.class), storage, mock(com.hs.storage.service.StorageService.class),
                    mock(AmenityRepository.class), mock(FurnishingItemRepository.class), statuses, branches, mock(ListingPolicyService.class));
            ReflectionTestUtils.setField(service, "notifications", notifications);
            ReflectionTestUtils.setField(service, "listingSnapshots", snapshots);
            ReflectionTestUtils.setField(service, "vietmap", vietmap);
            ReflectionTestUtils.setField(service, "mapper", new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        }
        ListingNotificationOutbox event() {
            var row = ArgumentCaptor.forClass(ListingNotificationOutbox.class); verify(outbox).save(row.capture()); return row.getValue();
        }

        void branch(String id) {
            var address = new com.hs.listing.model.BranchAddress();
            address.setRefId("vm:branch");
            address.setDisplay("Branch address");
            var branch = com.hs.listing.model.PropertyBranch.builder().id(id).ownerId("persisted-owner")
                    .category(ListingCategory.ROOM).address(address).build();
            when(branches.findByIdAndOwnerIdAndActiveTrue(id, "persisted-owner")).thenReturn(Optional.of(branch));
        }
    }

    private com.hs.listing.dto.request.CreateListingRequest createDummyRequest(String duplicateSourceListingId, String id) {
        return createDummyRequest(duplicateSourceListingId, id, "R202", com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT);
    }

    private com.hs.listing.dto.request.CreateListingRequest createDummyRequest(String duplicateSourceListingId, String id, String roomCode) {
        return createDummyRequest(duplicateSourceListingId, id, roomCode, com.hs.listing.model.constant.ListingSubmissionAction.SAVE_DRAFT);
    }

    private com.hs.listing.dto.request.CreateListingRequest createDummyRequest(String duplicateSourceListingId, String id, String roomCode, com.hs.listing.model.constant.ListingSubmissionAction action) {
        return createDummyRequest(duplicateSourceListingId, id, roomCode, action, null, null);
    }

    private com.hs.listing.dto.request.CreateListingRequest createDummyRequest(String duplicateSourceListingId, String id,
            String roomCode, ListingSubmissionAction action, String branchId, String roomId) {
        var pricing = new com.hs.listing.dto.request.ListingPricingRequest(
                java.math.BigDecimal.valueOf(4000000), "VND", com.hs.listing.model.constant.PriceUnit.MONTH,
                false, com.hs.listing.model.constant.DepositType.FIXED_AMOUNT,
                java.math.BigDecimal.valueOf(4000000), null,
                com.hs.listing.model.constant.PaymentCycle.MONTHLY, 12, false);

        var addressSource = new com.hs.listing.dto.request.ListingAddressSourceRequest(
                com.hs.listing.model.constant.ListingEnums.AddressSourceType.NEW,
                null, new com.hs.listing.dto.request.ListingAddressRequest("vm:test", null));

        var roomDetail = new com.hs.listing.dto.request.RoomDetailRequest(
                roomCode, 2, com.hs.listing.model.constant.ListingEnums.RestroomType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.KitchenType.PRIVATE, true,
                com.hs.listing.model.constant.ListingEnums.BalconyType.PRIVATE, false,
                com.hs.listing.model.constant.FurnishingStatus.UNFURNISHED,
                com.hs.listing.model.constant.ListingEnums.AccessType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.AccessHoursType.FLEXIBLE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                com.hs.listing.model.constant.ListingEnums.MeterType.PRIVATE,
                2, 2, com.hs.listing.model.constant.ListingEnums.ParkingPolicy.FREE);

        return new com.hs.listing.dto.request.CreateListingRequest(
                id, duplicateSourceListingId, branchId, action,
                "Title", "Description of property listing",
                com.hs.listing.model.constant.ListingCategory.ROOM,
                java.time.LocalDate.now(), java.math.BigDecimal.valueOf(25),
                null, null,
                pricing, null, null, null, null, roomDetail, null, null, null, null,
                addressSource, java.util.List.of(
                        new com.hs.listing.dto.request.ListingMediaRequest("st-dummy", null, com.hs.listing.model.constant.ListingEnums.MediaType.IMAGE, 0, true)),
                java.util.List.of(), java.util.List.of(), java.util.List.of(), roomId);
    }

    private boolean hasDeclaredField(Class<?> clazz, String fieldName) {
        try {
            clazz.getDeclaredField(fieldName);
            return true;
        } catch (NoSuchFieldException e) {
            return false;
        }
    }
}
