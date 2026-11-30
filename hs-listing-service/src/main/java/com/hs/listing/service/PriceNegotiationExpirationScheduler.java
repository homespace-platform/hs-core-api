package com.hs.listing.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PriceNegotiationExpirationScheduler {

    private final PriceNegotiationService priceNegotiationService;
    private final com.hs.common.time.BillingTime time;

    @Scheduled(fixedDelayString = "${price-negotiation.expiration-check-delay-ms}")
    public void expirePendingProposals() {
        int count = priceNegotiationService.expirePending(time.now());
        if (count > 0) {
            log.info("Expired {} price negotiation proposal(s)", count);
        }
    }
}
