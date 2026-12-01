package com.hmall.common.enums;

/** Roles signed into the access token. Platform administration is deliberately separate from merchant access. */
public final class UserRole {
    public static final int CONSUMER = 1;
    public static final int MERCHANT_ADMIN = 2;
    public static final int PLATFORM_ADMIN = 3;

    private UserRole() { }
}
