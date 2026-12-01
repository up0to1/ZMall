package com.hmall.user.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.user.authority.SourceAuthAuthenticator;
import com.hmall.user.authority.SourceAuthorizationCheckRequest;
import com.hmall.user.authority.SourceAuthorizationDecisionResponse;
import com.hmall.user.authority.SourceAuthorizationDecisionService;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("/users/internal/source-authority")
public class SourceAuthorizationInternalController {
    private final SourceAuthAuthenticator authenticator;
    private final SourceAuthorizationDecisionService decisionService;
    private final ObjectMapper objectMapper;

    public SourceAuthorizationInternalController(SourceAuthAuthenticator authenticator,
                                                 SourceAuthorizationDecisionService decisionService,
                                                 ObjectMapper objectMapper) {
        this.authenticator = authenticator;
        this.decisionService = decisionService;
        this.objectMapper = objectMapper;
    }

    @PostMapping(value = "/check", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> check(
            @RequestHeader(value = "X-Source-Client-Id", required = false) String clientId,
            @RequestHeader(value = "X-Source-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Source-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Source-Signature", required = false) String signature,
            @RequestBody byte[] rawBody,
            HttpServletRequest servletRequest) {
        if (servletRequest.getQueryString() != null) {
            return error(HttpStatus.BAD_REQUEST, "QUERY_NOT_SUPPORTED");
        }
        final String authenticatedClient;
        try {
            authenticatedClient = authenticator.authenticate(clientId, timestamp, nonce, signature,
                    servletRequest.getMethod(), servletRequest.getRequestURI(), rawBody);
        } catch (SourceAuthAuthenticator.SourceAuthException e) {
            return error(HttpStatus.UNAUTHORIZED, e.getReasonCode());
        } catch (DataAccessException e) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "SOURCE_AUTH_UNAVAILABLE");
        }
        final SourceAuthorizationCheckRequest request;
        try {
            request = objectMapper.readValue(rawBody, SourceAuthorizationCheckRequest.class);
        } catch (Exception e) {
            return error(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST");
        }
        if (!isValid(request)) {
            return error(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST");
        }
        try {
            SourceAuthorizationDecisionResponse decision = decisionService.decide(authenticatedClient, request);
            return ResponseEntity.ok(decision);
        } catch (DataAccessException | IllegalStateException e) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "SOURCE_AUTH_UNAVAILABLE");
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST");
        }
    }

    private ResponseEntity<ErrorResponse> error(HttpStatus status, String reasonCode) {
        return ResponseEntity.status(status).body(new ErrorResponse(reasonCode));
    }

    private boolean isValid(SourceAuthorizationCheckRequest request) {
        if (request.getSubjectUserId() == null || request.getSubjectUserId() <= 0
                || !matches(request.getSourceInstanceId(), "[A-Za-z0-9._-]{1,96}")
                || !matches(request.getResourceType(), "ACCOUNT|STORE|PLATFORM")
                || !matches(request.getCapability(), "[a-z][a-z0-9._-]{1,95}")
                || !matches(request.getPurpose(), "[a-z][a-z0-9._-]{1,95}")
                || request.getFields() == null || request.getFields().size() > 64) {
            return false;
        }
        if (request.getResourceId() != null
                && !matches(request.getResourceId(), "[A-Za-z0-9._:-]{1,128}")) {
            return false;
        }
        if ("ACCOUNT".equals(request.getResourceType())
                && !String.valueOf(request.getSubjectUserId()).equals(request.getResourceId())) {
            return false;
        }
        return request.getFields().stream().allMatch(field -> matches(field, "[A-Za-z0-9._:-]{1,128}"));
    }

    private boolean matches(String value, String pattern) {
        return value != null && value.matches(pattern);
    }

    public static final class ErrorResponse {
        private final String reasonCode;
        public ErrorResponse(String reasonCode) { this.reasonCode = reasonCode; }
        public String getReasonCode() { return reasonCode; }
    }
}
