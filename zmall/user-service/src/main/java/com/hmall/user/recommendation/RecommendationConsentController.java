package com.hmall.user.recommendation;

import com.hmall.common.utils.UserContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/browse-history/recommendation-consent")
public class RecommendationConsentController {
    private final RecommendationEventProducer producer;

    public RecommendationConsentController(RecommendationEventProducer producer) { this.producer = producer; }

    @PutMapping("/{store}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void change(@PathVariable long store, @RequestBody java.util.Map<String, Object> choice) {
        if (store <= 0 || choice == null || !choice.keySet().equals(java.util.Set.of("consent", "policyVersion"))
                || !(choice.get("consent") instanceof Boolean)
                || !RecommendationEventProducer.POLICY.equals(choice.get("policyVersion"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Explicit source consent required; grants are not writable");
        }
        producer.changeConsent(user(), store, (Boolean) choice.get("consent"));
    }

    @DeleteMapping("/{store}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable long store) {
        if (store <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        producer.changeConsent(user(), store, false);
    }

    @ExceptionHandler(RecommendationEventProducer.SyncConflict.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public java.util.Map<String,Object> pending() {
        return java.util.Map.of("reason_code", "SOURCE_CONSENT_SYNC_PENDING");
    }

    @ExceptionHandler(RecommendationEventProducer.SourceAccountDenied.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public java.util.Map<String,Object> denied() {
        return java.util.Map.of("reason_code", "SOURCE_ACCOUNT_DENIED");
    }

    private long user() {
        Long user = UserContext.getUser();
        if (user == null || user <= 0) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return user;
    }

}
