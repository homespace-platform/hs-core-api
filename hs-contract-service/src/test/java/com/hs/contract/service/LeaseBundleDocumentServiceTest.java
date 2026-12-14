package com.hs.contract.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.hs.common.advice.entity.AppException;
import com.hs.common.document.InternalDocumentError;
import com.hs.contract.blockchain.api.BlockchainProofError;
import com.hs.contract.blockchain.api.ContractDocumentIntegrityService;
import com.hs.contract.deposit.DepositAgreementService;
import com.hs.contract.model.Contract;
import com.hs.contract.model.ContractDocument;
import com.hs.contract.model.constant.*;
import com.hs.contract.repository.ContractDocumentRepository;
import com.hs.contract.repository.ContractRepository;
import com.hs.listing.model.RentalRequest;
import com.hs.listing.repository.RentalRequestRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LeaseBundleDocumentServiceTest {
    private static final String LEASE_PDF = "HD-20261214-A1B2C3_da_ky_hai_ben.pdf";
    private static final String DEPOSIT_PDF = "DC-20261214-F123ABCD_da_ky_hai_ben.pdf";
    private final ContractRepository contracts = mock(ContractRepository.class);
    private final ContractDocumentRepository documents = mock(ContractDocumentRepository.class);
    private final DepositAgreementService deposits = mock(DepositAgreementService.class);
    private final ContractDocumentIntegrityService integrity = mock(ContractDocumentIntegrityService.class);
    private final RentalRequestRepository rentals = mock(RentalRequestRepository.class);
    private final LeaseBundleDocumentService service = new LeaseBundleDocumentService(contracts, documents, deposits, integrity, rentals);
    private final RentalRequest rental = RentalRequest.builder().id("rental").ownerId("landlord").renterId("tenant")
            .depositAmount(BigDecimal.TEN).build();
    private Contract lease, deposit;

    @BeforeEach void setup() {
        lease = Contract.builder().id("lease").rentalRequestId("rental").landlordId("landlord").tenantId("tenant")
                .currentRevisionId("lr").status(ContractStatus.ACTIVE).signedAt(Instant.now()).build();
        deposit = Contract.builder().id("dep").rentalRequestId("rental").landlordId("landlord").tenantId("tenant")
                .currentRevisionId("dr").agreementKind("DEPOSIT").status(ContractStatus.ACTIVE).signedAt(Instant.now()).build();
        when(contracts.findById("lease")).thenReturn(Optional.of(lease));
        when(contracts.findById("dep")).thenReturn(Optional.of(deposit));
        when(rentals.findById("rental")).thenReturn(Optional.of(rental));
        when(deposits.find("rental")).thenReturn(Optional.of(deposit));
        when(documents.findByContractIdAndRevisionId("lease", "lr")).thenReturn(List.of(doc("lease-pdf", "lease", "lr")));
        when(documents.findByContractIdAndRevisionId("dep", "dr")).thenReturn(List.of(doc("dep-pdf", "dep", "dr")));
        for (String party : new String[]{"tenant", "landlord"}) {
            when(integrity.contentForParty("lease-pdf", party)).thenReturn(pdf("lease", LEASE_PDF));
            when(integrity.contentForParty("dep-pdf", party)).thenReturn(pdf("deposit", DEPOSIT_PDF));
        }
    }

    private static ContractDocument doc(String id, String contractId, String revisionId) {
        return ContractDocument.builder().id(id).contractId(contractId).revisionId(revisionId)
                .documentType(ContractDocumentType.PDF).purpose(DocumentPurpose.SIGNED_FINAL)
                .status(DocumentGenerationStatus.READY).storageObjectId("s-" + id).build();
    }

    private static ContractDocumentIntegrityService.VerifiedPdf pdf(String text, String name) {
        return new ContractDocumentIntegrityService.VerifiedPdf(text.getBytes(), name, null);
    }

    private int failure(String id, String recipient) {
        return assertThrows(AppException.class, () -> service.bundle(id, recipient)).getCode();
    }

    @Test void leaseAndDepositArriveTogetherForEitherParty() {
        for (String party : new String[]{"tenant", "landlord"}) {
            var files = service.bundle("lease", party);
            assertEquals(List.of(LEASE_PDF, DEPOSIT_PDF), files.stream().map(f -> f.fileName()).toList());
            assertArrayEquals("lease".getBytes(), files.get(0).bytes());
            assertArrayEquals("deposit".getBytes(), files.get(1).bytes());
        }
    }

    @Test void depositIsDeliveredAloneToEitherPartyWithoutLookingUpALease() {
        for (String party : new String[]{"tenant", "landlord"}) {
            var pdf = service.deposit("dep", party);
            assertEquals(DEPOSIT_PDF, pdf.fileName());
            assertArrayEquals("deposit".getBytes(), pdf.bytes());
        }
        verify(contracts, never()).findById("lease");
        verify(integrity, never()).contentForParty(eq("lease-pdf"), anyString());
    }

    @Test void onlyMissingNamesFallBackToTheContractNumber() {
        deposit.setContractNumber("DC-20261214-F123ABCD");
        for (String name : new String[]{null, " ", "Ban-coc-da-ky.pdf"}) {
            when(integrity.contentForParty("dep-pdf", "tenant")).thenReturn(pdf("deposit", name));
            assertEquals(name == null || name.isBlank() ? "DC-20261214-F123ABCD.pdf" : name,
                    service.deposit("dep", "tenant").fileName());
        }
    }

    @Test void onlyExplicitZeroDepositPermitsLeaseOnly() {
        when(deposits.find("rental")).thenReturn(Optional.empty());
        assertEquals(InternalDocumentError.NOT_READY.getCode(), failure("lease", "tenant"));
        rental.setDepositAmount(null);
        assertEquals(InternalDocumentError.NOT_READY.getCode(), failure("lease", "tenant"));
        rental.setDepositAmount(BigDecimal.ZERO);
        var files = service.bundle("lease", "tenant");
        assertEquals(1, files.size());
        assertEquals(LEASE_PDF, files.getFirst().fileName());
        assertEquals(InternalDocumentError.NOT_FOUND.getCode(), depositFailure("dep", "tenant"));
    }

    private int depositFailure(String id, String recipient) {
        return assertThrows(AppException.class, () -> service.deposit(id, recipient)).getCode();
    }

    @Test void missingDepositSignatureOrPdfKeepsTheEntireBundlePending() {
        deposit.setSignedAt(null);
        assertEquals(InternalDocumentError.NOT_READY.getCode(), failure("lease", "tenant"));
        assertEquals(InternalDocumentError.NOT_READY.getCode(), depositFailure("dep", "tenant"));
        deposit.setSignedAt(Instant.now());
        deposit.setStatus(ContractStatus.TENANT_SIGNATURE_PENDING);
        assertEquals(InternalDocumentError.NOT_READY.getCode(), depositFailure("dep", "tenant"));
        deposit.setStatus(ContractStatus.ACTIVE);
        var draft = doc("draft", "dep", "dr");
        draft.setPurpose(DocumentPurpose.SIGNED_LANDLORD);
        when(documents.findByContractIdAndRevisionId("dep", "dr")).thenReturn(List.of(draft));
        assertEquals(InternalDocumentError.NOT_READY.getCode(), failure("lease", "tenant"));
        assertEquals(InternalDocumentError.NOT_READY.getCode(), depositFailure("dep", "tenant"));
        verify(integrity, never()).contentForParty(eq("draft"), anyString());
    }

    @Test void delayedDeliveryStillIncludesBothSignedDocumentsAfterLeaseEnds() {
        lease.setStatus(ContractStatus.EXPIRED);
        deposit.setStatus(ContractStatus.CLOSED);
        assertEquals(2, service.bundle("lease", "tenant").size());
        deposit.setStatus(ContractStatus.TERMINATED);
        assertEquals(DEPOSIT_PDF, service.deposit("dep", "landlord").fileName());
    }

    @Test void foreignRentalPartiesAndIncorrectOrSupersededDepositLinksNeverReturnFiles() {
        deposit.setRentalRequestId("another");
        assertEquals(InternalDocumentError.INTEGRITY_FAILED.getCode(), failure("lease", "tenant"));
        deposit.setRentalRequestId("rental");
        deposit.setLandlordId("another");
        assertEquals(InternalDocumentError.INTEGRITY_FAILED.getCode(), failure("lease", "tenant"));
        assertEquals(InternalDocumentError.RECIPIENT_FORBIDDEN.getCode(), depositFailure("dep", "tenant"));
        deposit.setLandlordId("landlord");
        deposit.setParentContractId("child");
        assertEquals(InternalDocumentError.NOT_FOUND.getCode(), depositFailure("dep", "tenant"));
        deposit.setParentContractId(null);
        var replacement = Contract.builder().id("new").rentalRequestId("rental").landlordId("landlord").tenantId("tenant")
                .agreementKind("DEPOSIT").status(ContractStatus.ACTIVE).signedAt(Instant.now()).build();
        when(deposits.find("rental")).thenReturn(Optional.of(replacement));
        assertEquals(InternalDocumentError.NOT_FOUND.getCode(), depositFailure("dep", "tenant"));
        verifyNoInteractions(integrity);
    }

    @Test void strangerIsDeniedBeforeAnyFileIsRead() {
        assertEquals(InternalDocumentError.RECIPIENT_FORBIDDEN.getCode(), failure("lease", "stranger"));
        assertEquals(InternalDocumentError.RECIPIENT_FORBIDDEN.getCode(), failure("lease", null));
        assertEquals(InternalDocumentError.RECIPIENT_FORBIDDEN.getCode(), depositFailure("dep", "stranger"));
        assertEquals(InternalDocumentError.NOT_FOUND.getCode(), depositFailure("lease", "tenant"));
        verifyNoInteractions(integrity);
    }

    @Test void unknownLeaseOrDepositIdIsNotFound() {
        assertEquals(InternalDocumentError.NOT_FOUND.getCode(), failure("nope", "tenant"));
        assertEquals(InternalDocumentError.NOT_FOUND.getCode(), failure("dep", "tenant"));
    }

    @Test void leaseNotFullySignedOrPdfMissingIsNotReady() {
        lease.setSignedAt(null);
        assertEquals(InternalDocumentError.NOT_READY.getCode(), failure("lease", "tenant"));
        lease.setSignedAt(Instant.now());
        when(documents.findByContractIdAndRevisionId("lease", "lr")).thenReturn(List.of());
        assertEquals(InternalDocumentError.NOT_READY.getCode(), failure("lease", "tenant"));
    }

    @Test void anyFileFailingIntegrityFailsTheWholeBundle() {
        when(integrity.contentForParty("dep-pdf", "tenant")).thenThrow(new AppException(BlockchainProofError.DOCUMENT_INTEGRITY_MISMATCH));
        assertEquals(InternalDocumentError.INTEGRITY_FAILED.getCode(), depositFailure("dep", "tenant"));
        assertEquals(InternalDocumentError.INTEGRITY_FAILED.getCode(), failure("lease", "tenant"));
        doReturn(pdf("deposit", DEPOSIT_PDF)).when(integrity).contentForParty("dep-pdf", "tenant");
        when(integrity.contentForParty("lease-pdf", "tenant")).thenThrow(new AppException(BlockchainProofError.DOCUMENT_CONTENT_MISSING));
        assertEquals(InternalDocumentError.INTEGRITY_FAILED.getCode(), failure("lease", "tenant"));
    }

    @Test void providerOutageIsRetriableNeverSentUnverified() {
        when(integrity.contentForParty("lease-pdf", "tenant")).thenThrow(new AppException(BlockchainProofError.DOCUMENT_CONTENT_UNAVAILABLE));
        assertEquals(InternalDocumentError.NOT_READY.getCode(), failure("lease", "tenant"));
    }
}
