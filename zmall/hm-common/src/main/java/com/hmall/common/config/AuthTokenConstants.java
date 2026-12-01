package com.hmall.common.config;

/** Shared Redis key prefixes for authentication state. */
public final class AuthTokenConstants {
    public static final String REVOKED_USER_PREFIX = "auth:revoked-user:";

    private AuthTokenConstants() { }
}
