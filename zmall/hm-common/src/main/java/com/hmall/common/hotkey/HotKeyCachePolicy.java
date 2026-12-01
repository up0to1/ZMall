package com.hmall.common.hotkey;

import org.aspectj.lang.ProceedingJoinPoint;

/** Optional, domain-owned consistency policy. Unmatched methods retain legacy caching. */
public interface HotKeyCachePolicy {
    boolean supports(ProceedingJoinPoint call, HotKeyCache annotation);
    Object read(ProceedingJoinPoint call, HotKeyCache annotation) throws Throwable;
}
