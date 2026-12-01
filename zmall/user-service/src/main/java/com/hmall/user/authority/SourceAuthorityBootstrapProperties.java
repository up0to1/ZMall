package com.hmall.user.authority;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashSet;
import java.util.Set;

@ConfigurationProperties(prefix = "hm.source-authority.bootstrap")
public class SourceAuthorityBootstrapProperties {
    private boolean enabled;
    private Long subjectUserId;
    private String sourceInstanceId = "zmall-primary";
    private Set<String> capabilities = new HashSet<>();
    private String reasonRef;
    private String confirmation;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public Long getSubjectUserId() { return subjectUserId; }
    public void setSubjectUserId(Long subjectUserId) { this.subjectUserId = subjectUserId; }
    public String getSourceInstanceId() { return sourceInstanceId; }
    public void setSourceInstanceId(String sourceInstanceId) { this.sourceInstanceId = sourceInstanceId; }
    public Set<String> getCapabilities() { return capabilities; }
    public void setCapabilities(Set<String> capabilities) { this.capabilities = capabilities == null ? new HashSet<>() : new HashSet<>(capabilities); }
    public String getReasonRef() { return reasonRef; }
    public void setReasonRef(String reasonRef) { this.reasonRef = reasonRef; }
    public String getConfirmation() { return confirmation; }
    public void setConfirmation(String confirmation) { this.confirmation = confirmation; }
}
