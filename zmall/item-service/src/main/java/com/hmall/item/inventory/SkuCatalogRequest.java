package com.hmall.item.inventory;

import lombok.Data;
import lombok.EqualsAndHashCode;
import java.util.Map;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

/** PUT replaces these mutable display fields only; omitted optional fields become empty/zero. */
public final class SkuCatalogRequest {
    private SkuCatalogRequest() { }
    @Data public static class Fields {
        @JsonDeserialize(using=StrictTextDeserializer.class) private String name;
        private Integer price;
        @JsonDeserialize(using=StrictTextDeserializer.class) private String image;
        @JsonDeserialize(using=StrictTextDeserializer.class) private String barCode;
        private Integer sort;
    }
    @Data @EqualsAndHashCode(callSuper=true)
    public static class Create extends Fields {
        private Long itemId;
        @JsonDeserialize(using=StrictTextDeserializer.class) private String skuCode;
        @JsonDeserialize(contentUsing=StrictTextDeserializer.class) private Map<String,String> specification;
    }
    @Data @EqualsAndHashCode(callSuper=true)
    public static class Edit extends Fields { private Long expectedRevision; }
}
