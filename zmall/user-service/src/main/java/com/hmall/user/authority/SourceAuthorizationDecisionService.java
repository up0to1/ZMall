package com.hmall.user.authority;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service
public class SourceAuthorizationDecisionService {
    private final JdbcSourceAuthorizationStore store;
    private final SourceAuthorizationEvaluator evaluator;
    private final SourceAuthProperties properties;
    private final Clock clock;

    @Autowired
    public SourceAuthorizationDecisionService(JdbcSourceAuthorizationStore store,
                                              SourceAuthorizationEvaluator evaluator,
                                              SourceAuthProperties properties) {
        this(store, evaluator, properties, Clock.systemUTC());
    }

    SourceAuthorizationDecisionService(JdbcSourceAuthorizationStore store,
                                       SourceAuthorizationEvaluator evaluator,
                                       SourceAuthProperties properties, Clock clock) {
        this.store = store;
        this.evaluator = evaluator;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional
    public SourceAuthorizationDecisionResponse decide(String clientId, SourceAuthorizationCheckRequest request) {
        Instant checkedAt = clock.instant();
        String decisionId = UUID.randomUUID().toString();
        SourceAuthorizationEvaluator.Decision decision;
        if (request == null || request.getSourceInstanceId() == null
                || !properties.getInstanceId().equals(request.getSourceInstanceId())) {
            decision = new SourceAuthorizationEvaluator.Decision(false, "SOURCE_INSTANCE_MISMATCH",
                    request == null ? null : request.getResourceId(), 0L, 0L, 0L);
        } else {
            SourceAuthorizationEvaluator.Snapshot snapshot = store.loadCurrentSnapshot(request);
            decision = evaluator.evaluate(toEvaluatorRequest(request), snapshot, checkedAt);
        }
        if (request == null) {
            throw new IllegalArgumentException("Malformed authorization request");
        }
        store.appendDecision(clientId, request, decision, decisionId, checkedAt);
        SourceAuthorizationDecisionResponse response = SourceAuthorizationDecisionResponse.from(
                request, decision, decisionId, checkedAt);
        if (decision.isAllowed()) {
            String binding = com.hmall.common.connector.SourceAuthorizationLease.binding(
                    response.getSourceInstanceId(), response.getSubjectUserId(), response.getResolvedResourceId(),
                    response.getCapability(), response.getPurpose(), response.getAuthorizedFields(),
                    response.getCorrelationId(), response.getDecisionId());
            response.setAuthorizationLease(com.hmall.common.connector.SourceAuthorizationLease.issue(
                    properties.getClientSecrets().get(clientId), binding, checkedAt));
        }
        return response;
    }

    private SourceAuthorizationEvaluator.Request toEvaluatorRequest(SourceAuthorizationCheckRequest request) {
        return new SourceAuthorizationEvaluator.Request(request.getSourceInstanceId(), request.getSubjectUserId(),
                request.getResourceType(), request.getResourceId(), request.getCapability(), request.getPurpose(),
                request.getFields(), request.getCorrelationId());
    }
}
