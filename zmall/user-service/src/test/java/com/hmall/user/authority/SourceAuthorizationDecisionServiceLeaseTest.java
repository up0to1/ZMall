package com.hmall.user.authority;

import com.hmall.common.connector.SourceAuthorizationLease;
import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SourceAuthorizationDecisionServiceLeaseTest {
    private final String secret = "isolated-source-decision-secret-at-least-32-bytes";

    @Test void allowedDecisionIssuesAnOperationBoundLeaseAndDenialIssuesNone() {
        JdbcSourceAuthorizationStore store = mock(JdbcSourceAuthorizationStore.class);
        SourceAuthorizationEvaluator evaluator = mock(SourceAuthorizationEvaluator.class);
        SourceAuthProperties properties = new SourceAuthProperties();
        properties.setInstanceId("test-source");
        properties.setClientSecrets(Map.of("item-service", secret));
        when(evaluator.evaluate(any(), any(), any())).thenReturn(
                new SourceAuthorizationEvaluator.Decision(true, "ALLOW", "7", 1L, 2L, 3L),
                new SourceAuthorizationEvaluator.Decision(false, "DENY", "7", 1L, 0L, 0L));
        SourceAuthorizationCheckRequest request = new SourceAuthorizationCheckRequest();
        request.setSourceInstanceId("test-source"); request.setSubjectUserId(41L);
        request.setResourceType("STORE"); request.setResourceId("7"); request.setCapability("inventory.adjust");
        request.setPurpose("merchant_inventory_management"); request.setFields(Set.of("inventory"));
        request.setCorrelationId("operation-1");
        var service = new SourceAuthorizationDecisionService(store, evaluator, properties);
        var allowed = service.decide("item-service", request);
        assertTrue(allowed.isAllowed());
        String binding = SourceAuthorizationLease.binding("test-source", 41L, "7", request.getCapability(),
                request.getPurpose(), request.getFields(), "operation-1", allowed.getDecisionId());
        SourceAuthorizationLease.verify(secret, allowed.getAuthorizationLease(), binding).requireValid();
        var denied = service.decide("item-service", request);
        assertFalse(denied.isAllowed());
        assertNull(denied.getAuthorizationLease());
    }
}
