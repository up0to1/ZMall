package com.hmall.item.inventory;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "hm.source-authority.item-client")
public class ConnectorSourceAuthorityProperties {
    private String clientId = "item-service";
    private String sharedSecret = "";
    private String sourceInstanceId = "zmall-primary";
    private String userServiceUrl = "http://user-service";
    private int timeoutMillis = 2000;

    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }
    public String getSharedSecret() { return sharedSecret; }
    public void setSharedSecret(String sharedSecret) { this.sharedSecret = sharedSecret; }
    public String getSourceInstanceId() { return sourceInstanceId; }
    public void setSourceInstanceId(String sourceInstanceId) { this.sourceInstanceId = sourceInstanceId; }
    public String getUserServiceUrl() { return userServiceUrl; }
    public void setUserServiceUrl(String userServiceUrl) { this.userServiceUrl = userServiceUrl; }
    public int getTimeoutMillis() { return timeoutMillis; }
    public void setTimeoutMillis(int timeoutMillis) { this.timeoutMillis = timeoutMillis; }
}
