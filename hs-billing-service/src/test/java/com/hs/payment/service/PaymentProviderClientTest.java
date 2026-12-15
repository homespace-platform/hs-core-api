package com.hs.payment.service;

import com.hs.common.advice.entity.AppException;
import com.hs.payment.advice.PaymentErrorCode;
import com.hs.payment.dto.EthPaymentDtos;
import com.hs.payment.membership.MembershipOrder;
import com.hs.payment.model.EthPaymentQuote;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PaymentProviderClientTest {
    private HttpServer server;
    private PaymentProviderClient client;
    private final AtomicReference<String> body = new AtomicReference<>();
    private final JsonMapper json = JsonMapper.builder().build();
    private final String key = "test".repeat(10);

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client = new PaymentProviderClient("http://127.0.0.1:" + server.getAddress().getPort(), key);
    }

    @AfterEach void stop() { server.stop(0); }

    private void reply(String path, int status, Object payload) {
        server.createContext("/internal/v1/" + path, request -> {
            try (request) {
                if (!key.equals(request.getRequestHeaders().getFirst("X-Payment-Secret"))
                        || !"POST".equals(request.getRequestMethod())
                        || (path.endsWith("authenticate") && !"ipn".equals(request.getRequestHeaders().getFirst("X-Secret-Key")))) {
                    request.sendResponseHeaders(401, -1);
                    return;
                }
                body.set(new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                var bytes = json.writeValueAsBytes(payload);
                request.sendResponseHeaders(status, bytes.length);
                request.getResponseBody().write(bytes);
            }
        });
    }

    @Test void settlementAckMustMatchTheWholeCommand() {
        var accepted = new PaymentProviderClient.Settlement("s","SEPAY","tx","o",49000,"RESERVED");
        reply("settlements",200,accepted);
        client.settle(accepted);
        assertThrows(AppException.class, () -> client.settle(
                new PaymentProviderClient.Settlement("s","SEPAY","tx","o",49000,"APPLIED")));
    }

    @Test void sepayRequiresAuthenticationAndAnOrderBoundForm() {
        reply("sepay/authenticate", 200, true);
        assertFalse(client.authenticate(null));
        assertTrue(client.authenticate("ipn"));
        reply("sepay/checkout", 200, Map.of("paymentUrl","https://example.invalid/pay",
                "formFields",Map.of("order_invoice_number","a","order_amount","49000","signature","sig")));
        assertEquals("sig", client.checkout("a",49000,"Starter").formFields().get("signature"));
        assertThrows(AppException.class, () -> client.checkout("b",49000,"Starter"));
    }

    @Test void verifiesTransactionAndQuoteIdentityBeforeAcceptingProviderResult() {
        var q = new EthPaymentQuote();
        q.setPaymentId("id");
        var time = Instant.now();
        reply("eth/verify",200,Map.of("paymentId","id","txHash","tx","minedAt",time));
        assertEquals(time,client.verify(q,"tx"));
        assertThrows(AppException.class, () -> client.verify(q,"other"));
        reply("eth/finalized-unpaid",200,Map.of("paymentId","different"));
        assertThrows(AppException.class, () -> client.requireFinalizedUnpaid(q));
    }

    @Test void forwardsOrderAndExpiryAndPreservesEthErrors() {
        var order = new MembershipOrder();
        order.setId("order");
        order.setOwnerId("owner");
        order.setAmountVnd(49000);
        order.setExpiresAt(Instant.now().plusSeconds(300));
        reply("eth/quote",422,Map.of("code","ETH_QUOTE_ALREADY_ISSUED"));
        var error = assertThrows(AppException.class, () -> client.issue(order,
                new EthPaymentDtos.CreateQuote("challenge","signature"), null));
        assertEquals(PaymentErrorCode.ETH_QUOTE_ALREADY_ISSUED.getCode(),error.getCode());
        assertEquals("owner",json.readTree(body.get()).get("ownerId").asString());
        assertEquals(order.getExpiresAt(),Instant.parse(json.readTree(body.get()).get("expiresAt").asString()));
    }

    @Test void failsClosedOnUnavailability() {
        reply("eth/verify",503,Map.of());
        var error = assertThrows(AppException.class, () -> client.verify(new EthPaymentQuote(),"tx"));
        assertEquals(503,error.getStatusCode().value());
        server.stop(0);
        assertThrows(AppException.class, () -> client.authenticate("ipn"));
    }
}
