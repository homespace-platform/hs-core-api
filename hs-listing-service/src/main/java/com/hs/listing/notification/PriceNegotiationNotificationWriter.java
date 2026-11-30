package com.hs.listing.notification;

import com.hs.listing.model.PriceNegotiation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Durable price-negotiation notifications. Reuses the rental request outbox table and publisher
 * (column rental_request_id holds the negotiation id, which is also the Kafka key). The payload carries only
 * negotiationId, recipientSide and the sanitized current listing title: no money, names or reasons.
 */
@Service
public class PriceNegotiationNotificationWriter {
    public enum Side { OWNER, RENTER }
    public enum Event {
        PRICE_NEGOTIATION_SUBMITTED, PRICE_NEGOTIATION_ACCEPTED, PRICE_NEGOTIATION_REJECTED,
        PRICE_NEGOTIATION_AUTO_REJECTED, PRICE_NEGOTIATION_EXPIRED
    }
    private static final DateTimeFormatter TIMESTAMP = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private final JsonMapper json = JsonMapper.builder().build();
    private final RentalRequestNotificationOutboxRepository outbox;
    private final String topic;

    public PriceNegotiationNotificationWriter(RentalRequestNotificationOutboxRepository outbox,
            @Value("${notification.events-topic:homespace.notification.events.v1}") String topic) {
        this.outbox = outbox;
        this.topic = topic;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(PriceNegotiation negotiation, Event type, Side side) {
        String recipient = side == Side.OWNER ? negotiation.getOwnerId() : negotiation.getRenterId();
        if (negotiation.getId() == null || negotiation.getId().isBlank()) throw new IllegalStateException("Price negotiation id missing");
        if (recipient == null || recipient.isBlank()) throw new IllegalStateException("Price negotiation recipient missing");
        String eventId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        Map<String, String> data = new HashMap<>();
        data.put("negotiationId", negotiation.getId());
        data.put("recipientSide", side.name());
        if (negotiation.getListing() != null && negotiation.getListing().getTitle() != null) {
            String title = negotiation.getListing().getTitle().replaceAll("[<>\\p{Cntrl}]", " ")
                    .replaceAll("\\s+", " ").trim();
            if (!title.isEmpty()) data.put("listingTitle", title.substring(0, Math.min(title.length(), 120)).trim());
        }
        String payload = json.writeValueAsString(Map.of(
                "eventId", eventId, "eventType", type.name(), "version", 1,
                "occurredAt", TIMESTAMP.format(now), "recipients", List.of(recipient),
                "data", data));
        outbox.save(new RentalRequestNotificationOutbox(eventId, negotiation.getId(), topic, payload, now));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueBoth(PriceNegotiation negotiation, Event type) {
        enqueue(negotiation, type, Side.OWNER);
        enqueue(negotiation, type, Side.RENTER);
    }
}
