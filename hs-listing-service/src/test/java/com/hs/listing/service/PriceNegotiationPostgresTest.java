package com.hs.listing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hs.common.advice.entity.AppException;
import com.hs.listing.dto.request.CreatePriceNegotiationRequest;
import com.hs.listing.model.Listing;
import com.hs.listing.model.PriceNegotiation;
import com.hs.listing.model.constant.*;
import com.hs.listing.notification.PriceNegotiationNotificationWriter;
import com.hs.listing.notification.RentalRequestNotificationOutboxRepository;
import com.hs.listing.repository.ListingRepository;
import com.hs.listing.repository.ListingStatusHistoryRepository;
import com.hs.listing.repository.PriceNegotiationRepository;
import com.hs.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/** Opt-in: use HS_TEST_PG_URL pointing ONLY to a throwaway database (create-drop schema). */
@EnabledIfEnvironmentVariable(named = "HS_TEST_PG_URL", matches = ".+")
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=${HS_TEST_PG_URL}",
        "spring.datasource.username=${HS_TEST_PG_USER:postgres}",
        "spring.datasource.password=${HS_TEST_PG_PASSWORD:test}",
        "spring.datasource.hikari.connection-init-sql=SET lock_timeout TO '5s'",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.open-in-view=false"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({PriceNegotiationService.class, PriceNegotiationNotificationWriter.class})
class PriceNegotiationPostgresTest {
    @SpringBootConfiguration
    @EntityScan("com.hs")
    @EnableJpaRepositories(basePackageClasses = {PriceNegotiationRepository.class, ListingRepository.class,
            ListingStatusHistoryRepository.class, RentalRequestNotificationOutboxRepository.class})
    @EnableJpaAuditing
    static class Config {
        @Bean ObjectMapper mapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    private static final Instant NOW = Instant.now();
    @Autowired PriceNegotiationService service;
    @Autowired ListingRepository listings;
    @Autowired PriceNegotiationRepository negotiations;
    @Autowired ListingStatusHistoryRepository history;
    @Autowired RentalRequestNotificationOutboxRepository outbox;
    @MockitoBean UserRepository users;
    @MockitoBean com.hs.user.repository.KycVerificationRepository kyc;
    @MockitoBean com.hs.storage.config.StorageProperties storage;

    @BeforeEach
    void setup() {
        when(users.findAllById(org.mockito.ArgumentMatchers.<Iterable<String>>any())).thenReturn(List.of());
        outbox.deleteAllInBatch();
        negotiations.deleteAllInBatch();
        history.deleteAllInBatch();
        listings.deleteAllInBatch();
    }

    private Listing listing() {
        return listings.saveAndFlush(Listing.builder().id(UUID.randomUUID().toString()).ownerId("owner")
                .title("Phòng thương lượng").description("Dữ liệu kiểm thử").category(ListingCategory.ROOM)
                .status(ListingStatus.PUBLISHED).availableFrom(LocalDate.now()).areaM2(BigDecimal.TEN)
                .priceAmount(new BigDecimal("5000000")).currency("VND").priceUnit(PriceUnit.MONTH).negotiable(true)
                .depositType(DepositType.MONTH_COUNT).depositMonths(1).depositAmount(new BigDecimal("5000000"))
                .minimumLeaseMonths(1).paymentCycle(PaymentCycle.MONTHLY).build());
    }

    private PriceNegotiation pending(Listing l, String renter, String amount) {
        return negotiations.saveAndFlush(PriceNegotiation.builder().id(UUID.randomUUID().toString()).listing(l)
                .ownerId("owner").renterId(renter).proposedAmount(new BigDecimal(amount))
                .listingPriceAtRequest(new BigDecimal("5000000")).status(PriceNegotiationStatus.PENDING)
                .respondBy(NOW.plusSeconds(3600)).build());
    }

    @Test
    void concurrentAcceptsOfTwoProposalsLeaveExactlyOneAcceptedAndTheOtherAutoRejected() throws Exception {
        var l = listing();
        var a = pending(l, "tenant-a", "4000000");
        var b = pending(l, "tenant-b", "4200000");

        var outcomes = race(() -> accept(a.getId()), () -> accept(b.getId()));

        assertEquals(1, outcomes.stream().filter(Boolean::booleanValue).count());
        assertEquals(1, negotiations.findByListingIdAndStatus(l.getId(), PriceNegotiationStatus.ACCEPTED).size());
        var winner = negotiations.findByListingIdAndStatus(l.getId(), PriceNegotiationStatus.ACCEPTED).getFirst();
        assertEquals(1, negotiations.findByListingIdAndStatus(l.getId(), PriceNegotiationStatus.AUTO_REJECTED).size());
        assertTrue(negotiations.findByListingIdAndStatus(l.getId(), PriceNegotiationStatus.PENDING).isEmpty());
        var after = listings.findById(l.getId()).orElseThrow();
        assertEquals(0, winner.getProposedAmount().compareTo(after.getPriceAmount()));
        assertEquals(0, new BigDecimal("5000000").compareTo(after.getDepositAmount()));
        assertEquals(1, history.count());
        assertEquals(2, outbox.count());
    }

    private boolean accept(String id) {
        try {
            service.accept("owner", id);
            return true;
        } catch (AppException e) {
            return false;
        }
    }

    @Test
    void wrongOwnerAcceptChangesNothing() {
        var l = listing();
        var a = pending(l, "tenant-a", "4000000");
        assertThrows(AppException.class, () -> service.accept("intruder", a.getId()));
        assertEquals(0, new BigDecimal("5000000").compareTo(listings.findById(l.getId()).orElseThrow().getPriceAmount()));
        assertEquals(PriceNegotiationStatus.PENDING, negotiations.findById(a.getId()).orElseThrow().getStatus());
        assertEquals(0, outbox.count());
    }

    @Test
    void createExpiryAndListingHookPersistAndNotify() {
        var l = listing();
        var created = service.create("tenant-a", new CreatePriceNegotiationRequest(l.getId(), new BigDecimal("4000000"), null));
        assertEquals(PriceNegotiationStatus.PENDING, created.status());
        assertEquals(1, outbox.count());
        assertEquals(1, service.expirePendingForListing(l.getId(), null));
        assertEquals(PriceNegotiationStatus.EXPIRED, negotiations.findById(created.id()).orElseThrow().getStatus());
        assertEquals(3, outbox.count()); // submitted + expired for both sides

        var n = pending(l, "tenant-b", "4000000");
        n.setRespondBy(NOW.minusSeconds(5));
        negotiations.saveAndFlush(n);
        assertEquals(1, service.expirePending(NOW));
        assertEquals(0, service.expirePending(NOW));
        assertEquals(5, outbox.count());
    }

    private <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var futures = List.of(first, second).stream().map(action -> executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Start timed out");
                return action.call();
            })).toList();
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            return List.of(futures.get(0).get(15, TimeUnit.SECONDS), futures.get(1).get(15, TimeUnit.SECONDS));
        }
    }
}
