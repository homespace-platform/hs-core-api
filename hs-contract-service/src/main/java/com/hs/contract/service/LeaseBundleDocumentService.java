package com.hs.contract.service;

import com.hs.common.advice.entity.AppException;
import com.hs.common.document.InternalDocumentError;
import com.hs.common.document.InternalDocumentFile;
import com.hs.contract.blockchain.api.ContractDocumentIntegrityService;
import com.hs.contract.deposit.DepositAgreementService;
import com.hs.contract.deposit.DepositFieldCatalog;
import com.hs.contract.model.Contract;
import com.hs.contract.model.ContractDocument;
import com.hs.contract.model.constant.ContractDocumentType;
import com.hs.contract.model.constant.ContractStatus;
import com.hs.contract.model.constant.DocumentGenerationStatus;
import com.hs.contract.model.constant.DocumentPurpose;
import com.hs.contract.repository.ContractDocumentRepository;
import com.hs.contract.repository.ContractRepository;
import com.hs.listing.repository.RentalRequestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Notification-only: the signed deposit PDF alone, or the lease and its required deposit PDF, each verified
 * with the same integrity check as the user-facing download. Deliberately not transactional: the integrity check
 * persists its own result.
 */
@Service
@RequiredArgsConstructor
public class LeaseBundleDocumentService {
    /** {@link ContractDocumentIntegrityService} codes that mean the stored file cannot be trusted. */
    private static final int INTEGRITY_MISMATCH = 6083, CONTENT_MISSING = 6085;
    private final ContractRepository contracts;
    private final ContractDocumentRepository documents;
    private final DepositAgreementService depositAgreements;
    private final ContractDocumentIntegrityService integrity;
    private final RentalRequestRepository rentals;

    public InternalDocumentFile deposit(String agreementId, String recipientId) {
        Contract deposit = signedRoot(agreementId, recipientId, DepositFieldCatalog.KIND);
        Contract linked = linkedDeposit(deposit);
        if (linked == null || !agreementId.equals(linked.getId())) throw InternalDocumentError.NOT_FOUND.exception();
        return file(deposit, recipientId);
    }

    public List<InternalDocumentFile> bundle(String leaseId, String recipientId) {
        Contract lease = signedRoot(leaseId, recipientId, null);
        Contract deposit = linkedDeposit(lease);
        InternalDocumentFile leasePdf = file(lease, recipientId);
        return deposit == null ? List.of(leasePdf) : List.of(leasePdf, file(deposit, recipientId));
    }

    private Contract signedRoot(String id, String recipientId, String kind) {
        Contract root = contracts.findById(id).orElseThrow(InternalDocumentError.NOT_FOUND::exception);
        if (root.getParentContractId() != null || !Objects.equals(root.getAgreementKind(), kind)
                || root.getRentalRequestId() == null || root.getRentalRequestId().isBlank()) {
            throw InternalDocumentError.NOT_FOUND.exception();
        }
        if (recipientId == null || recipientId.isBlank()
                || !recipientId.equals(root.getLandlordId()) && !recipientId.equals(root.getTenantId())) {
            throw InternalDocumentError.RECIPIENT_FORBIDDEN.exception();
        }
        requireSigned(root);
        return root;
    }

    private Contract linkedDeposit(Contract root) {
        var rental = rentals.findById(root.getRentalRequestId()).orElseThrow(InternalDocumentError.NOT_FOUND::exception);
        if (!Objects.equals(root.getLandlordId(), rental.getOwnerId()) || !Objects.equals(root.getTenantId(), rental.getRenterId()))
            throw InternalDocumentError.RECIPIENT_FORBIDDEN.exception();
        if (DepositAgreementService.isExempt(rental)) return null;
        Contract deposit = depositAgreements.find(rental.getId()).orElseThrow(InternalDocumentError.NOT_READY::exception);
        if (!DepositAgreementService.isDeposit(deposit) || deposit.getParentContractId() != null
                || !rental.getId().equals(deposit.getRentalRequestId())
                || !Objects.equals(rental.getOwnerId(), deposit.getLandlordId())
                || !Objects.equals(rental.getRenterId(), deposit.getTenantId())) {
            throw InternalDocumentError.INTEGRITY_FAILED.exception();
        }
        requireSigned(deposit);
        return deposit;
    }

    private static void requireSigned(Contract contract) {
        // Delayed email delivery can happen after a signed agreement has ended.
        var status = contract.getStatus();
        if (contract.getSignedAt() == null || status != ContractStatus.ACTIVE && status != ContractStatus.EXPIRED
                && status != ContractStatus.CLOSED && status != ContractStatus.TERMINATED)
            throw InternalDocumentError.NOT_READY.exception();
    }

    private InternalDocumentFile file(Contract contract, String recipientId) {
        ContractDocument document = contract.getCurrentRevisionId() == null ? null
                : documents.findByContractIdAndRevisionId(contract.getId(), contract.getCurrentRevisionId()).stream()
                .filter(d -> d.getPurpose() == DocumentPurpose.SIGNED_FINAL && d.getDocumentType() == ContractDocumentType.PDF
                        && d.getStatus() == DocumentGenerationStatus.READY && d.getStorageObjectId() != null && !d.getStorageObjectId().isBlank())
                .max(Comparator.comparing(ContractDocument::getGeneratedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(ContractDocument::getId, Comparator.nullsFirst(Comparator.naturalOrder())))
                .orElse(null);
        if (document == null) throw InternalDocumentError.NOT_READY.exception();
        try {
            var pdf = integrity.contentForParty(document.getId(), recipientId);
            String name = pdf.fileName() == null || pdf.fileName().isBlank()
                    ? contract.getContractNumber() + ".pdf" : pdf.fileName();
            return new InternalDocumentFile(name, pdf.bytes());
        } catch (AppException failure) {
            if (failure.getCode() == INTEGRITY_MISMATCH || failure.getCode() == CONTENT_MISSING) throw InternalDocumentError.INTEGRITY_FAILED.exception();
            // Provider/chain outage (6084) or forbidden: transient outage is retried by the caller, never sent unverified.
            if (failure.getStatusCode().value() == 403) throw InternalDocumentError.RECIPIENT_FORBIDDEN.exception();
            throw InternalDocumentError.NOT_READY.exception();
        }
    }
}
