package com.hmall.trade.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.dto.AddressDTO;
import com.hmall.trade.domain.po.OrderDetail;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class BuyerQuoteProof {
    private final byte[] secret;
    private final ObjectMapper json = new ObjectMapper();

    public BuyerQuoteProof(@Value("${mallwork.buyer-checkout.signing-key:}") String key) {
        secret = key.getBytes(StandardCharsets.UTF_8);
    }

    public String issue(long buyer, AddressDTO address, List<OrderDetail> details, int amount, int shipping) {
        String prefix = UUID.randomUUID() + "." + (Instant.now().getEpochSecond() + 300);
        return prefix + "." + signature(prefix,buyer,address,details,amount,shipping);
    }

    public String requestKey(String proof) {
        if (proof == null || !proof.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.[0-9]{10}\\.[A-Za-z0-9_-]{43}"))
            throw CheckoutException.invalid();
        return "buyer-preview:" + proof.substring(0,36);
    }

    public void verify(String proof,long buyer,AddressDTO address,List<OrderDetail> details,int amount,int shipping) {
        requestKey(proof);
        String[] parts = proof.split("\\.");
        if (address == null || !Long.valueOf(buyer).equals(address.getUserId()) ||
                Long.parseLong(parts[1]) <= Instant.now().getEpochSecond() ||
                !MessageDigest.isEqual(parts[2].getBytes(StandardCharsets.US_ASCII),
                    signature(parts[0]+"."+parts[1],buyer,address,details,amount,shipping).getBytes(StandardCharsets.US_ASCII)))
            throw new CheckoutException(409,"CHECKOUT_PREVIEW_CHANGED","预览已过期或订单内容已变更，请重新确认");
    }

    private String signature(String prefix,long buyer,AddressDTO address,List<OrderDetail> details,int amount,int shipping) {
        if (secret.length < 32) throw CheckoutException.unconfirmed();
        List<List<Object>> lines = new ArrayList<>();
        details.stream().sorted(Comparator.comparing(OrderDetail::getSkuId)).forEach(line ->
                lines.add(Arrays.asList(line.getItemId(),line.getSkuId(),line.getNum(),line.getPrice(),line.getSkuRevision())));
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret,"HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(json.writeValueAsBytes(Arrays.asList(
                    "zmall-buyer-checkout-v1",prefix,buyer,address.getId(),address.getContact(),address.getMobile(),
                    address.getProvince(),address.getCity(),address.getTown(),address.getStreet(),lines,amount,shipping))));
        } catch (java.security.GeneralSecurityException | java.io.IOException unavailable) {
            throw CheckoutException.unconfirmed();
        }
    }
}
