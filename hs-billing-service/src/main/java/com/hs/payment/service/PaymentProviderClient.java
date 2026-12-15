package com.hs.payment.service;

import com.hs.common.advice.entity.AppException;
import com.hs.listing.advice.ListingErrorCode;
import com.hs.payment.advice.PaymentErrorCode;
import com.hs.payment.dto.EthPaymentDtos;
import com.hs.payment.membership.MembershipOrder;
import com.hs.payment.model.EthPaymentQuote;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/** Internal provider operations only. Core retains all order locks, quota writes and receipts. */
@Component
public class PaymentProviderClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final JsonMapper json = JsonMapper.builder().build();
    private final String base;
    private final String secret;

    public PaymentProviderClient(@Value("${PAYMENT_SERVICE_URL:}") String base,
                                 @Value("${PAYMENT_INTERNAL_SECRET:}") String secret) {
        this.base = base.replaceFirst("/+$", "");
        this.secret = secret;
    }

    public record Form(String paymentUrl, Map<String, String> formFields) {}
    private record QuoteRequest(String orderId, String ownerId, int amountVnd, Instant expiresAt,
                                Instant upgradeDeadline, String challengeId, String signature, EthPaymentQuote previous) {}
    private record Verified(String paymentId, String txHash, Instant minedAt) {}
    private record Unpaid(String paymentId) {}
    public record Settlement(String id, String provider, String transactionNo, String orderId, int amountVnd, String state) {}

    public void settle(Settlement command) {
        if (!command.equals(post("settlements", command, null, Settlement.class))) throw unavailable();
    }

    public Form checkout(String orderId, int amountVnd, String description) {
        Form form = post("sepay/checkout", Map.of("orderId", orderId, "amountVnd", amountVnd,
                "description", description), null, Form.class);
        if (form.paymentUrl() == null || form.paymentUrl().isBlank() || form.formFields() == null
                || !orderId.equals(form.formFields().get("order_invoice_number"))
                || !String.valueOf(amountVnd).equals(form.formFields().get("order_amount"))
                || form.formFields().getOrDefault("signature", "").isBlank()) throw unavailable();
        return form;
    }

    public boolean authenticate(String supplied) {
        if (supplied == null || supplied.isBlank() || !supplied.matches("[!-~]+")) return false;
        return post("sepay/authenticate", Map.of(), supplied, Boolean.class);
    }

    public EthPaymentDtos.Challenge challenge(String orderId, String ownerId, String wallet) {
        return post("eth/challenge", Map.of("orderId", orderId, "ownerId", ownerId, "wallet", wallet),
                null, EthPaymentDtos.Challenge.class);
    }

    public EthPaymentQuote issue(MembershipOrder order, EthPaymentDtos.CreateQuote request, EthPaymentQuote previous) {
        var body = new QuoteRequest(order.getId(), order.getOwnerId(), order.getAmountVnd(), order.getExpiresAt(),
                order.isUpgrade() ? order.getUpgradeDeadline() : null, request.challengeId(), request.signature(), previous);
        return post("eth/quote", body, null, EthPaymentQuote.class);
    }

    public Instant verify(EthPaymentQuote quote, String txHash) {
        var verified = post("eth/verify", Map.of("quote", quote, "txHash", txHash), null, Verified.class);
        if (!quote.getPaymentId().equals(verified.paymentId()) || !txHash.equals(verified.txHash())
                || verified.minedAt() == null) throw unavailable();
        return verified.minedAt();
    }

    public void requireFinalizedUnpaid(EthPaymentQuote quote) {
        var result = post("eth/finalized-unpaid", quote, null, Unpaid.class);
        if (!quote.getPaymentId().equals(result.paymentId())) throw unavailable();
    }

    private <T> T post(String path, Object body, String ipnKey, Class<T> type) {
        if (base.isBlank() || secret.isBlank() || secret.length() < 32) throw unavailable();
        try {
            var request = HttpRequest.newBuilder(URI.create(base + "/internal/v1/" + path))
                    .timeout(Duration.ofSeconds(path.startsWith("eth/") ? 25 : 5))
                    .header("Content-Type", "application/json")
                    .header("X-Payment-Secret", secret)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            if (ipnKey != null) request.header("X-Secret-Key", ipnKey);
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 422) {
                String code = json.readTree(response.body()).path("code").asString("");
                if ("MEMBERSHIP_PROVIDER_NOT_CONFIGURED".equals(code))
                    throw new AppException(ListingErrorCode.MEMBERSHIP_PROVIDER_NOT_CONFIGURED);
                if (code.startsWith("ETH_")) throw new AppException(PaymentErrorCode.valueOf(code));
            }
            if (response.statusCode() != 200) throw unavailable();
            T value = json.readValue(response.body(), type);
            if (value == null) throw unavailable();
            return value;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | JacksonException | IllegalArgumentException failure) {
            throw unavailable();
        }
    }

    private static AppException unavailable() {
        return new AppException(PaymentErrorCode.MEMBERSHIP_GATEWAY_UNAVAILABLE);
    }
}
