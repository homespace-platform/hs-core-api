package com.hs.contract.config;

import com.hs.contract.dto.request.CreateContractTemplateRequest;
import com.hs.contract.dto.response.ContractTemplateResponse;
import com.hs.contract.dto.response.ContractTemplateVersionResponse;
import com.hs.contract.model.ContractTemplate;
import com.hs.contract.repository.ContractTemplateRepository;
import com.hs.contract.service.ContractTemplateService;
import com.hs.listing.model.constant.ListingCategory;
import com.hs.storage.dto.response.StorageObjectResponse;
import com.hs.storage.service.StorageService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SystemTemplateSeederTest {
    ContractTemplateRepository repo = mock(ContractTemplateRepository.class);
    ContractTemplateService service = mock(ContractTemplateService.class);
    StorageService storage = mock(StorageService.class);
    SystemTemplateSeeder seeder = new SystemTemplateSeeder(repo, service, storage);

    @Test
    void seedsAllSixMissingSlotsAndPublishes() {
        StorageObjectResponse stored = mock(StorageObjectResponse.class);
        when(stored.id()).thenReturn("s1");
        when(storage.uploadDirect(any(), anyString(), anyString(), any(), anyString(), isNull(), any(), eq("system"))).thenReturn(stored);
        when(service.createTemplate(any())).thenReturn(ContractTemplateResponse.builder().id("t1").build());
        when(service.getVersions("t1")).thenReturn(List.of(ContractTemplateVersionResponse.builder().id("v1").build()));

        seeder.seedMissing();

        var req = ArgumentCaptor.forClass(CreateContractTemplateRequest.class);
        verify(service, times(6)).createTemplate(req.capture());
        verify(service, times(6)).publishVersion("t1", "v1");
        assertThat(req.getAllValues()).extracting(CreateContractTemplateRequest::getDocumentKind)
                .containsExactly("LEASE", "LEASE", "LEASE", "DEPOSIT", "DEPOSIT", "DEPOSIT");
        // all 6 bundled files are on the classpath and non-empty
        verify(storage, times(6)).uploadDirect(argThat(b -> b.length > 1000), anyString(), anyString(), any(), anyString(), isNull(), any(), eq("system"));
    }

    @Test
    void bundledFilesPassThePublishGate() throws Exception {
        var analyzer = new com.hs.contract.service.engine.TemplateAnalysisService(new com.hs.contract.service.engine.ContractFieldCatalog());
        for (var seed : SystemTemplateSeeder.SEEDS) {
            try (var in = new org.springframework.core.io.ClassPathResource("system-templates/" + seed.file()).getInputStream()) {
                var v = analyzer.analyzeTemplate(in, seed.category(), seed.kind());
                // Same three checks publishVersion uses to block a version.
                assertThat(v.getInvalidPlaceholders()).as(seed.file()).isEmpty();
                assertThat(v.getMissingRequiredFields()).as(seed.file()).isEmpty();
                assertThat(v.getWarnings()).as(seed.file()).isEmpty();
            }
        }
    }

    @Test
    void leavesExistingSlotAloneAndOneFailureDoesNotStopOthers() {
        when(repo.findSystemTemplatesByCategoryAndKind(ListingCategory.HOUSE, "LEASE")).thenReturn(List.of(new ContractTemplate()));
        when(storage.uploadDirect(any(), anyString(), anyString(), any(), anyString(), isNull(), any(), anyString()))
                .thenThrow(new RuntimeException("storage down"));

        seeder.seedMissing();

        verify(storage, never()).uploadDirect(any(), eq("HomeSpace_01_Hop_Dong_Thue_Nha_Nguyen_Can.docx"), anyString(), any(), anyString(), any(), any(), anyString());
        verify(storage, times(5)).uploadDirect(any(), anyString(), anyString(), any(), anyString(), isNull(), any(), anyString());
        verify(service, never()).createTemplate(any());
    }
}
