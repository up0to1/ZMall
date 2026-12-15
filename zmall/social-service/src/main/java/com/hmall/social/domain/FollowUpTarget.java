package com.hmall.social.domain;

import lombok.Value;

/** Private buyer view only. Keep snowflake IDs exact in the browser. */
@Value
public class FollowUpTarget {
    String orderId;
    String id;
    String name;
    String reviewedAt;
}
