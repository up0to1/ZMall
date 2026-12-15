package com.hmall.trade.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.dto.BuyerReturnCommand;
import com.hmall.common.config.JsonConfig;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.trade.controller.ReturnCaseController;
import com.hmall.trade.controller.ReturnCaseInventoryReviewController;
import com.hmall.trade.controller.ReturnCasePaymentReviewController;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReturnCaseHttpContractTest {
    private final ObjectMapper json = new ObjectMapper();
    private static final String OPEN = "{\"action\":\"open\",\"order_id\":\"9007199254740993\",\"package_id\":\"41\","
            + "\"approved\":true,\"request_key\":\"buyer-return-1\",\"reason\":\"尺码不合适\","
            + "\"lines\":[{\"order_detail_id\":\"9007199254740995\",\"quantity\":1}]}";

    @Test void rejectsMerchantActionForgedBuyerDuplicateLinesAndNumericIds() throws Exception {
        assertEquals(Map.of(9007199254740995L, 1), BuyerReturnCommand.parse(json.readTree(OPEN)).getLines());
        for (String invalid : List.of(OPEN.replace("\"open\"", "\"receive\""),
                OPEN.replace("\"approved\":true", "\"approved\":false"),
                OPEN.replace("\"approved\":true", "\"approved\":true,\"buyer_id\":\"73\""),
                OPEN.replace("\"9007199254740993\"", "9007199254740993"),
                OPEN.replace("\"9007199254740993\"", "\"9223372036854775808\""),
                OPEN.replace("}]", "},{\"order_detail_id\":\"9007199254740995\",\"quantity\":1}]"))) {
            assertThrows(IllegalArgumentException.class, () -> BuyerReturnCommand.parse(json.readTree(invalid)));
        }
    }

    @Test void buyerRefundHistoryExposesOnlyScopedStatesAndConfirmedMinorUnits() throws Exception {
        var receiptService = new ReturnReceiptService(null, null) {
            @Override public ReturnReceiptLedger.BuyerHistory buyerHistory(long orderId, long packageId) {
                assertEquals(9007199254740993L, orderId);
                assertEquals(41L, packageId);
                return new ReturnReceiptLedger.BuyerHistory(List.of(
                        new ReturnReceiptLedger.BuyerBatch(9007199254740997L, 9007199254740999L, "PENDING", null),
                        new ReturnReceiptLedger.BuyerBatch(9007199254740997L, 9007199254740998L, "SETTLED", 2500L)), false);
            }
        };
        var builder = Jackson2ObjectMapperBuilder.json();
        new JsonConfig().jackson2ObjectMapperBuilderCustomizer().customize(builder);
        var sourceMapper = builder.build();
        var mvc = MockMvcBuilders.standaloneSetup(new ReturnCaseController(null, receiptService, sourceMapper))
                .setMessageConverters(new ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(sourceMapper)).build();
        String request = "{\"action\":\"refunds\",\"order_id\":\"9007199254740993\",\"package_id\":\"41\"}";
        String result = mvc.perform(post("/orders/internal/mallwork-buyer-returns")
                    .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var document = json.readTree(result);
        assertEquals("9007199254740993", document.path("order_id").textValue());
        var batches = document.path("refund_batches");
        assertEquals("9007199254740999", batches.get(0).path("receipt_id").textValue());
        assertTrue(batches.get(0).get("refunded_minor").isNull());
        assertEquals(4, batches.get(0).size());
        assertTrue(batches.get(1).path("refunded_minor").isIntegralNumber());
        assertEquals(2500, batches.get(1).path("refunded_minor").intValue());
        mvc.perform(post("/orders/internal/mallwork-buyer-returns").contentType(MediaType.APPLICATION_JSON)
                .content(request.replace("}", ",\"buyer_id\":\"41\"}"))).andExpect(status().isBadRequest());
    }

    @Test void nativeAndInternalRoutesUseSameBuyerCommandAndKeepSnowflakeIdsAsStrings() throws Exception {
        var calls = new AtomicInteger();
        var service = new ReturnCaseService(null, null, null, null) {
            @Override public CaseView open(long orderId, long packageId, String key, String reason,
                                           Map<Long, Integer> lines) {
                assertEquals(9007199254740993L, orderId);
                assertEquals(41L, packageId);
                assertEquals(Map.of(9007199254740995L, 1), lines);
                calls.incrementAndGet();
                return new CaseView(9007199254740997L, reason, "PENDING_APPROVAL", 1, null, null,
                        LocalDateTime.of(2026, 12, 12, 12, 0), LocalDateTime.of(2026, 12, 12, 12, 0),
                        List.of(new LineView(9007199254740995L, 1, 0)), null);
            }
            @Override public PackageView overview(long orderId, long packageId, boolean merchant) {
                if (merchant) throw new ForbiddenException("无权读取他人包裹");
                return new PackageView(true, List.of(new AvailableLine(9007199254740995L, "针织衫", 2)),
                        List.of(), false);
            }
        };
        var builder = Jackson2ObjectMapperBuilder.json();
        new JsonConfig().jackson2ObjectMapperBuilderCustomizer().customize(builder);
        ObjectMapper sourceMapper = builder.build();
        var mvc = MockMvcBuilders.standaloneSetup(new ReturnCaseController(service, null, sourceMapper))
                .setMessageConverters(new ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(sourceMapper)).build();
        for (String path : List.of("/orders/returns", "/orders/internal/mallwork-buyer-returns")) {
            String result = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(OPEN))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            var item = json.readTree(result).path("return_case");
            assertEquals("9007199254740997", item.path("case_id").textValue());
            assertTrue(item.path("version").isIntegralNumber());
        }
        String body = mvc.perform(post("/orders/returns").contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"list\",\"order_id\":\"9007199254740993\",\"package_id\":\"41\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertTrue(json.readTree(body).path("available_lines").get(0).path("available_quantity").isIntegralNumber());
        mvc.perform(post("/orders/returns").contentType(MediaType.APPLICATION_JSON)
                        .content(OPEN.replace("\"approved\":true", "\"approved\":false,\"approved\":true")))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/orders/merchant/9007199254740993/packages/41/returns")).andExpect(status().isForbidden());
        assertEquals(2, calls.get());
    }

    @Test void inventoryReviewRejectsActorOverridesAndRequiresExplicitPlatformClosure() throws Exception {
        var recorded = new AtomicInteger();
        var service = new ReturnCaseInventoryReviewService(null, null, null, actor -> false) {
            @Override public void explain(long orderId, long packageId, long receiptId, String note) {
                assertEquals(91L, orderId);
                assertEquals(13L, packageId);
                assertEquals(9007199254740999L, receiptId);
                recorded.incrementAndGet();
            }
            @Override public void close(long receiptId, String note) {
                assertEquals(9007199254740999L, receiptId);
                assertEquals("missing proof", note);
                recorded.incrementAndGet();
            }
        };
        var mvc = MockMvcBuilders.standaloneSetup(new ReturnCaseInventoryReviewController(service, json))
                .setMessageConverters(new ByteArrayHttpMessageConverter(), new MappingJackson2HttpMessageConverter(json)).build();
        String explanation = "/orders/merchant/91/packages/13/returns/inventory-explanation";
        String closure = "/orders/admin/return-inventory-reviews/9007199254740999/close";
        for (String body : List.of(
                "{\"receipt_id\":9007199254740999,\"note\":\"missing proof\"}",
                "{\"receipt_id\":\"9007199254740999\",\"note\":\"missing proof\",\"actor_id\":\"70\"}")) {
            mvc.perform(post(explanation).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        }
        for (String body : List.of(
                "{\"note\":\"missing proof\"}",
                "{\"approved\":false,\"note\":\"missing proof\"}",
                "{\"approved\":false,\"approved\":true,\"note\":\"missing proof\"}",
                "{\"approved\":true,\"note\":\"missing proof\",\"restock\":true}")) {
            mvc.perform(post(closure).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        }
        assertEquals(0, recorded.get());
        mvc.perform(post(explanation).contentType(MediaType.APPLICATION_JSON)
                .content("{\"receipt_id\":\"9007199254740999\",\"note\":\"missing proof\"}")).andExpect(status().isOk());
        mvc.perform(post(closure).contentType(MediaType.APPLICATION_JSON)
                .content("{\"approved\":true,\"note\":\"missing proof\"}")).andExpect(status().isOk());
        assertEquals(2, recorded.get());
    }

    @Test void paymentReviewRejectsInjectedEvidenceAndRequiresExplicitApproval() throws Exception {
        var calls = new AtomicInteger();
        var service = new ReturnCasePaymentReviewService(null, null, null, null, actor -> false) {
            @Override public void resolve(long caseId, long version, Decision decision, String note) {
                assertEquals(9007199254740999L, caseId);
                assertEquals(1, version);
                assertEquals(Decision.RESUME, decision);
                assertEquals("checked", note);
                calls.incrementAndGet();
            }
        };
        var mvc = MockMvcBuilders.standaloneSetup(new ReturnCasePaymentReviewController(service, json))
                .setMessageConverters(new ByteArrayHttpMessageConverter(), new MappingJackson2HttpMessageConverter(json)).build();
        String path = "/orders/admin/return-payment-reviews/9007199254740999/resolve";
        String valid = "{\"approved\":true,\"decision\":\"RESUME\",\"version\":1,\"note\":\"checked\"}";
        for (String body : List.of(valid.replace("true", "false"), valid.replace("true", "true,\"approved\":true"),
                valid.replace("RESUME", "REFUND"), valid.replace(":1,", ":0,"),
                valid.replace("}", ",\"actor_id\":\"7\"}"), valid.replace("}", ",\"payment_ledger_id\":\"64\"}"))) {
            mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        }
        assertEquals(0, calls.get());
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(valid)).andExpect(status().isOk());
        assertEquals(1, calls.get());
    }

    @Test void packageHistoryRequiresAValidReadCursor() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new ReturnCaseController(null, null, json))
                .setMessageConverters(new ByteArrayHttpMessageConverter(), new MappingJackson2HttpMessageConverter(json)).build();
        String list = "{\"action\":\"list\",\"order_id\":\"91\",\"package_id\":\"13\"}";
        for (String cursor : List.of("0", "01", "-1", "9223372036854775808")) {
            mvc.perform(post("/orders/returns").param("before", cursor).contentType(MediaType.APPLICATION_JSON)
                    .content(list)).andExpect(status().isBadRequest());
            mvc.perform(get("/orders/merchant/91/packages/13/returns/receipts").param("before", cursor))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/orders/returns").param("before", "10").contentType(MediaType.APPLICATION_JSON)
                .content(OPEN)).andExpect(status().isBadRequest());
    }
}
