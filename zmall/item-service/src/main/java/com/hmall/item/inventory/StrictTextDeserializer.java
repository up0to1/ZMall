package com.hmall.item.inventory;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;

/** Jackson's String coercion is otherwise allowed even when scalar-to-number coercion is disabled. */
public class StrictTextDeserializer extends JsonDeserializer<String> {
    @Override public String deserialize(JsonParser parser,DeserializationContext context) throws IOException {
        if(!parser.hasToken(JsonToken.VALUE_STRING)) throw JsonMappingException.from(parser,"必须为JSON字符串");
        return parser.getText();
    }
}
