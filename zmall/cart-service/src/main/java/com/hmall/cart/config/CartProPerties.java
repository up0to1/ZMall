package com.hmall.cart.config;


import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "hm.cart")
public class CartProPerties {
    /** Default cart limit when hm.cart.max-items is omitted by a workstation profile. */
    private int maxItems = 20;
}
