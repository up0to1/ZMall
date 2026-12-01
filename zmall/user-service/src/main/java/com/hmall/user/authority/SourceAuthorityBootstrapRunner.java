package com.hmall.user.authority;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@ConditionalOnProperty(prefix = "hm.source-authority.bootstrap", name = "enabled", havingValue = "true")
public class SourceAuthorityBootstrapRunner implements ApplicationRunner {
    private static final String REQUIRED_CONFIRMATION = "PROVISION_INITIAL_PLATFORM_SUPERADMIN";
    private final SourceAuthorityBootstrapProperties properties;
    private final SourceAuthorityProvisioningService provisioningService;

    public SourceAuthorityBootstrapRunner(SourceAuthorityBootstrapProperties properties,
                                          SourceAuthorityProvisioningService provisioningService) {
        this.properties = properties;
        this.provisioningService = provisioningService;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!REQUIRED_CONFIRMATION.equals(properties.getConfirmation())) {
            throw new IllegalStateException("Controlled source-authority bootstrap confirmation is missing");
        }
        provisioningService.bootstrapInitialPlatformOperator(properties.getSubjectUserId(),
                properties.getSourceInstanceId(), properties.getCapabilities(), properties.getReasonRef());
        log.warn("Initial platform operator bootstrap completed or already matches: subjectUserId={}",
                properties.getSubjectUserId());
    }
}
