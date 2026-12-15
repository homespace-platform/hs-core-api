package com.hs.payment.service;

import com.hs.common.advice.entity.AppException;
import com.hs.listing.advice.ListingErrorCode;
import com.hs.listing.membership.MembershipService;
import com.hs.payment.advice.PaymentErrorCode;
import com.hs.payment.dto.EthPaymentDtos;
import com.hs.payment.membership.MembershipCheckoutService;
import com.hs.payment.membership.MembershipOrder;
import com.hs.payment.membership.MembershipOrderRepository;
import com.hs.payment.model.EthPaymentQuote;
import com.hs.payment.repository.EthPaymentQuoteRepository;
import com.hs.payment.membership.MembershipSagaOrchestrator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class EthPaymentService {
    private final MembershipOrderRepository orders;
    private final MembershipService memberships;
    private final EthPaymentQuoteRepository quotes;
    private final PaymentProviderClient provider;
    private final MembershipSagaOrchestrator saga;

    public EthPaymentDtos.Challenge challenge(String orderId, String ownerId, String wallet) {
        payable(orderId, ownerId);
        if (wallet == null || wallet.isBlank()) throw new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID);
        return provider.challenge(orderId, ownerId, wallet);
    }

    @Transactional
    public EthPaymentDtos.Quote quote(String orderId, String ownerId, EthPaymentDtos.CreateQuote request) {
        memberships.lockOwner(ownerId);
        MembershipOrder order = orders.lockById(orderId)
                .orElseThrow(() -> new AppException(ListingErrorCode.MEMBERSHIP_ORDER_NOT_FOUND));
        requirePayable(order, ownerId);
        var previous = quotes.findFirstByOrderIdOrderByExpiresAtDesc(orderId).orElse(null);
        var issued = provider.issue(order, request, previous);
        if (previous != null && previous.getPaymentId().equals(issued.getPaymentId())) {
            if (previous.getConfirmedAt() != null || !Instant.now().isBefore(previous.getExpiresAt()))
                throw new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID);
            return response(previous);
        }
        if (!orderId.equals(issued.getOrderId()) || issued.getAmountVnd() == null
                || issued.getAmountVnd().compareTo(BigDecimal.valueOf(order.getAmountVnd())) != 0
                || issued.getPaymentId() == null || !issued.getPaymentId().matches("0x[0-9a-fA-F]{64}")
                || issued.getSignature() == null || !issued.getSignature().matches("0x[0-9a-fA-F]{130}")
                || issued.getTransactionHash() != null || issued.getConfirmedAt() != null
                || issued.getExpiresAt() == null || !Instant.now().isBefore(issued.getExpiresAt())
                || issued.getExpiresAt().isAfter(order.getExpiresAt())
                || (order.isUpgrade() && order.getUpgradeDeadline() != null
                    && !issued.getExpiresAt().isBefore(order.getUpgradeDeadline())))
            throw new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID);
        quotes.save(issued);
        return response(issued);
    }

    @Transactional(readOnly = true)
    public EthPaymentDtos.Status status(String orderId, String ownerId) {
        MembershipOrder order = orders.findById(orderId)
                .orElseThrow(() -> new AppException(ListingErrorCode.MEMBERSHIP_ORDER_NOT_FOUND));
        if (!ownerId.equals(order.getOwnerId())) throw new AppException(ListingErrorCode.LISTING_FORBIDDEN);
        if (order.getProvider() != MembershipOrder.Provider.ETH)
            throw new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID);
        return quotes.findFirstByOrderIdOrderByExpiresAtDesc(orderId)
                .map(quote -> new EthPaymentDtos.Status(order.getStatus().name(), quote.getPaymentId(),
                        quote.getTransactionHash(), quote.getAmountWei(), quote.getExpiresAt(), quote.getConfirmedAt()))
                .orElse(new EthPaymentDtos.Status(order.getStatus().name(), null, null, null, null, null));
    }

    public MembershipCheckoutService.OrderView settle(String orderId, String ownerId, EthPaymentDtos.Settle request) {
        MembershipOrder preview = orders.findById(orderId)
                .orElseThrow(() -> new AppException(ListingErrorCode.MEMBERSHIP_ORDER_NOT_FOUND));
        if (!ownerId.equals(preview.getOwnerId())) throw new AppException(ListingErrorCode.LISTING_FORBIDDEN);
        if (preview.getProvider() != MembershipOrder.Provider.ETH)
            throw new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID);
        EthPaymentQuote quote = quotes.findById(request.paymentId())
                .orElseThrow(() -> new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID));
        if (!orderId.equals(quote.getOrderId()) || request.txHash() == null
                || !request.txHash().matches("0x[0-9a-fA-F]{64}"))
            throw new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID);
        String txHash = request.txHash().toLowerCase(Locale.ROOT);
        if (quote.getConfirmedAt() != null) {
            if (txHash.equals(quote.getTransactionHash())) return MembershipCheckoutService.OrderView.from(preview);
            throw new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID);
        }
        if (preview.getAmountVnd() != quote.getAmountVnd().intValueExact())
            throw new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID);
        provider.verify(quote, txHash);
        saga.verified(preview, txHash.substring(2), quote.getPaymentId());
        return MembershipCheckoutService.OrderView.from(orders.findById(orderId).orElseThrow());
    }

    private MembershipOrder payable(String orderId, String ownerId) {
        MembershipOrder order = orders.findById(orderId)
                .orElseThrow(() -> new AppException(ListingErrorCode.MEMBERSHIP_ORDER_NOT_FOUND));
        requirePayable(order, ownerId);
        return order;
    }

    private void requirePayable(MembershipOrder order, String ownerId) {
        if (!ownerId.equals(order.getOwnerId())) throw new AppException(ListingErrorCode.LISTING_FORBIDDEN);
        if (order.getProvider() != MembershipOrder.Provider.ETH
                || order.getStatus() != MembershipOrder.Status.PENDING
                || !Instant.now().isBefore(order.getExpiresAt()))
            throw new AppException(PaymentErrorCode.ETH_PAYMENT_INVALID);
        saga.requireUnsettled(order.getId());
    }

    private static EthPaymentDtos.Quote response(EthPaymentQuote quote) {
        return new EthPaymentDtos.Quote(quote.getPaymentId(), quote.getPayerWallet(), quote.getRecipientWallet(),
                quote.getAmountVnd(), quote.getEthVnd(), quote.getAmountWei(), quote.getPriceUpdatedAt(),
                quote.getExpiresAt(), 11155111L, quote.getContractAddress(), quote.getSignature());
    }
}
