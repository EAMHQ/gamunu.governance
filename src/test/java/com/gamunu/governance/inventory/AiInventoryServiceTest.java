// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.inventory;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

class AiInventoryServiceTest {

    @Test
    void factsheetLabelsReadinessAsAnIndicatorNotCertification() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        AiInventoryService service = new AiInventoryService(jdbcTemplate);
        AiInventoryService.RegisteredAsset asset = new AiInventoryService.RegisteredAsset(
                "asset-1",
                "tenant-a",
                "test-model",
                "Test Provider",
                "owner@example.com",
                AiInventoryService.LifecycleStage.PRODUCTION,
                "LOW",
                "Test purpose",
                10,
                0,
                25.0
        );
        doReturn(List.of(asset))
                .when(jdbcTemplate)
                .query(anyString(),
                        org.mockito.ArgumentMatchers.<RowMapper<AiInventoryService.RegisteredAsset>>any());

        service.refreshAssetInventory();

        Map<String, Object> factsheet = service.generateAutomatedFactsheet("tenant-a", "test-model")
                .orElseThrow();

        assertEquals("OPERATIONAL_READINESS_INDICATOR", factsheet.get("assessmentType"));
        assertEquals("INDICATORS_MET_NOT_CERTIFICATION", factsheet.get("auditReadinessStatus"));
        assertTrue(factsheet.get("assessmentDisclaimer").toString()
                .contains("not a compliance determination"));
    }
}
