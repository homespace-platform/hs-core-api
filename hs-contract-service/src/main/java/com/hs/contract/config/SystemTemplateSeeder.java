package com.hs.contract.config;

import com.hs.contract.dto.request.CreateContractTemplateRequest;
import com.hs.contract.repository.ContractTemplateRepository;
import com.hs.contract.service.ContractTemplateService;
import com.hs.listing.model.constant.ListingCategory;
import com.hs.storage.model.constant.StoragePurpose;
import com.hs.storage.model.constant.StorageVisibility;
import com.hs.storage.service.StorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Seeds the 6 bundled system Word templates (lease + deposit per category) when that slot has none.
 * Any existing system template for the slot, even archived by an admin, is left alone.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SystemTemplateSeeder {
    static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    record Seed(String kind, ListingCategory category, String name, String file) {}

    static final List<Seed> SEEDS = List.of(
            new Seed("LEASE", ListingCategory.HOUSE, "Hợp đồng thuê nhà nguyên căn", "HomeSpace_01_Hop_Dong_Thue_Nha_Nguyen_Can.docx"),
            new Seed("LEASE", ListingCategory.APARTMENT, "Hợp đồng thuê căn hộ chung cư", "HomeSpace_02_Hop_Dong_Thue_Can_Ho_Chung_Cu.docx"),
            new Seed("LEASE", ListingCategory.ROOM, "Hợp đồng thuê phòng trọ", "HomeSpace_03_Hop_Dong_Thue_Phong_Tro.docx"),
            new Seed("DEPOSIT", ListingCategory.HOUSE, "Hợp đồng đặt cọc nhà nguyên căn", "HomeSpace_01_Hop_Dong_Dat_Coc_Nha_Nguyen_Can.docx"),
            new Seed("DEPOSIT", ListingCategory.APARTMENT, "Hợp đồng đặt cọc căn hộ chung cư", "HomeSpace_02_Hop_Dong_Dat_Coc_Can_Ho_Chung_Cu.docx"),
            new Seed("DEPOSIT", ListingCategory.ROOM, "Hợp đồng đặt cọc phòng trọ", "HomeSpace_03_Hop_Dong_Dat_Coc_Phong_Tro.docx"));

    private final ContractTemplateRepository templateRepository;
    private final ContractTemplateService templateService;
    private final StorageService storageService;

    // Runs after AgreementTemplateMigration (document_kind column + unique slot index).
    @Order(Ordered.LOWEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void seedMissing() {
        for (Seed seed : SEEDS) {
            try {
                seedOne(seed);
            } catch (Exception e) {
                // Never block startup; another instance may have won the unique slot, or storage is down.
                log.warn("System template seed skipped kind={} category={}: {}", seed.kind(), seed.category(), e.getMessage());
            }
        }
    }

    void seedOne(Seed seed) throws Exception {
        if (!templateRepository.findSystemTemplatesByCategoryAndKind(seed.category(), seed.kind()).isEmpty()) return;
        byte[] bytes;
        try (var in = new ClassPathResource("system-templates/" + seed.file()).getInputStream()) {
            bytes = in.readAllBytes();
        }
        var stored = storageService.uploadDirect(bytes, seed.file(), DOCX, StoragePurpose.CONTRACT_DOCUMENT,
                "CONTRACT_TEMPLATE", null, StorageVisibility.PRIVATE, "system");
        var template = templateService.createTemplate(new CreateContractTemplateRequest(
                seed.name(), "Mẫu hệ thống HomeSpace (tự nạp khi khởi động)", seed.category(), seed.kind(),
                stored.id(), seed.file()));
        String versionId = templateService.getVersions(template.getId()).get(0).getId();
        templateService.publishVersion(template.getId(), versionId);
        log.info("Seeded system template kind={} category={} id={}", seed.kind(), seed.category(), template.getId());
    }
}
