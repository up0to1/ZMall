package com.hmall.item.inventory;

/** The source permission service could not provide a fresh, verifiable decision. */
public class SourceAuthorizationUnavailableException extends RuntimeException {
    public SourceAuthorizationUnavailableException(String message) { super(message); }
    public SourceAuthorizationUnavailableException(String message, Throwable cause) { super(message, cause); }
}
