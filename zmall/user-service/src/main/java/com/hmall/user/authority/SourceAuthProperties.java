package com.hmall.user.authority;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

@ConfigurationProperties(prefix = "hm.source-authority")
public class SourceAuthProperties {
    private String instanceId = "zmall-primary";
    private java.util.Set<String> checkoutAddressClientIds = new java.util.HashSet<>();

    public java.util.Set<String> getCheckoutAddressClientIds() { return checkoutAddressClientIds; }
    public void setCheckoutAddressClientIds(java.util.Set<String> ids) {
        checkoutAddressClientIds = ids == null ? new java.util.HashSet<>() : new java.util.HashSet<>(ids);
    }
    private Map<String, String> clientSecrets = new HashMap<>();
    private java.util.Set<String> mallworkClientIds = new java.util.HashSet<>();

    public java.util.Set<String> getMallworkClientIds() { return mallworkClientIds; }
    public void setMallworkClientIds(java.util.Set<String> clientIds) {
        mallworkClientIds = clientIds == null ? new java.util.HashSet<>() : new java.util.HashSet<>(clientIds);
    }

    public String getInstanceId() { return instanceId; }
    public void setInstanceId(String instanceId) { this.instanceId = instanceId; }
    public Map<String, String> getClientSecrets() { return clientSecrets; }
    public void setClientSecrets(Map<String, String> clientSecrets) {
        this.clientSecrets = clientSecrets == null ? new HashMap<>() : new HashMap<>(clientSecrets);
    }
}
