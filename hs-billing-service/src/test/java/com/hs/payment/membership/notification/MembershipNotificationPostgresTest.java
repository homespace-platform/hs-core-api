package com.hs.payment.membership.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hs.listing.membership.*;
import com.hs.payment.membership.*;
import com.hs.payment.repository.EthPaymentQuoteRepository;
import com.hs.payment.service.PaymentProviderClient;
import com.hs.payment.service.EthPaymentService;
import com.hs.payment.model.EthPaymentQuote;
import com.hs.payment.dto.EthPaymentDtos;
import com.hs.user.model.User;
import com.hs.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="HS_TEST_PG_URL",matches="jdbc:postgresql://[^/]+/core_notification_rollout_test_[A-Za-z0-9]+")
@DataJpaTest(showSql=false) @AutoConfigureTestDatabase(replace=AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties={"spring.datasource.url=${HS_TEST_PG_URL}","spring.datasource.username=${HS_TEST_PG_USER}",
    "spring.datasource.password=${HS_TEST_PG_PASSWORD}","spring.jpa.hibernate.ddl-auto=create-drop","spring.jpa.open-in-view=false",
    "homespace.time.simulated-at=",
    "spring.datasource.hikari.connection-init-sql=SET lock_timeout TO '5s'"})
@Transactional(propagation=Propagation.NOT_SUPPORTED)
@Import({MembershipSagaOrchestrator.class,MembershipCheckoutService.class,MembershipService.class,com.hs.common.time.BillingTime.class,MembershipNotificationWriter.class,EthPaymentService.class,MembershipPaymentApplier.class})
class MembershipNotificationPostgresTest {
    @SpringBootConfiguration @EntityScan("com.hs") @EnableJpaAuditing
    @EnableJpaRepositories(basePackageClasses={MembershipOrderRepository.class,MembershipOverpaymentRepository.class,
        UserRepository.class,MembershipPeriodRepository.class,EthPaymentQuoteRepository.class,
        com.hs.listing.repository.ListingStatusHistoryRepository.class})
    static class Config {}
    @Autowired UserRepository users;
    @Autowired MembershipSagaRepository sagas;
    @Autowired MembershipSagaOrchestrator coordinator;
    @Autowired MembershipOrderRepository orders;
    @Autowired MembershipOverpaymentRepository overpayments;
    @Autowired MembershipPeriodRepository memberships;
    @Autowired MembershipEventRepository events;
    @Autowired MembershipNotificationOutboxRepository outbox;
    @Autowired MembershipCheckoutService service;
    @Autowired EthPaymentService eth;
    @Autowired EthPaymentQuoteRepository quotes;
    @Autowired PlatformTransactionManager manager;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean MembershipNotificationWriter writer;
    @MockitoBean com.hs.payment.receipt.MembershipReceiptService receipts;
    @MockitoBean PaymentProviderClient chain;
    final ObjectMapper json=new ObjectMapper();
    MembershipOrder order;
    @BeforeEach void fixture(){
        sagas.deleteAllInBatch();outbox.deleteAllInBatch();quotes.deleteAllInBatch();overpayments.deleteAllInBatch();orders.deleteAllInBatch();events.deleteAllInBatch();memberships.deleteAllInBatch();users.deleteAllInBatch();
        User u=new User();u.setId(UUID.randomUUID().toString());u.setUsername("membership-test");u.setEmail("membership@example.invalid");users.saveAndFlush(u);
        order=new MembershipOrder();order.setId(UUID.randomUUID().toString().replace("-",""));order.setOwnerId(u.getId());
        order.setTier(MembershipTier.STARTER);order.setAmountVnd(49000);order.setStatus(MembershipOrder.Status.PENDING);
        order.setProvider(MembershipOrder.Provider.SEPAY);order.setCreatedAt(Instant.now());order.setExpiresAt(Instant.now().plusSeconds(900));orders.saveAndFlush(order);
    }
    com.fasterxml.jackson.databind.JsonNode callback(String tx){
        var root=json.createObjectNode().put("notification_type","ORDER_PAID");
        root.putObject("order").put("order_invoice_number",order.getId()).put("order_status","CAPTURED").put("order_currency","VND").put("order_amount","49000");
        root.putObject("transaction").put("transaction_id",tx).put("transaction_status","APPROVED").put("transaction_type","PAYMENT")
            .put("transaction_currency","VND").put("transaction_amount","49000");return root;
    }
    // Dedicated local Payment instance with test-only credentials and a disposable database.
    @Test @EnabledIfEnvironmentVariable(named="HS_SAGA_TEST_PORT",matches="[0-9]{4,5}")
    void realPaymentHttpCanResumeAfterLostAckAndCompensate() {
        var remote=new PaymentProviderClient("http://127.0.0.1:"+System.getenv("HS_SAGA_TEST_PORT"),"saga-test-only-".repeat(3));
        assertTrue(remote.authenticate("test-ipn"));
        var lost=new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> {
            PaymentProviderClient.Settlement cmd=call.getArgument(0);
            remote.settle(cmd);
            if (cmd.state().equals("RESERVED") && !lost.getAndSet(true)) throw new IllegalStateException("lost response");
            return null;
        }).when(chain).settle(any());
        var first=order.getId()+"1";
        assertThrows(IllegalStateException.class,()->service.sepayIpn(callback(first)));
        assertEquals(0,memberships.count());
        var saved=sagas.findAll().getFirst();
        assertEquals(MembershipSaga.State.COMPLETED,coordinator.retry(saved.getId()).getState());
        assertTrue(service.sepayIpn(callback(first)));
        var second=order.getId()+"2";
        assertTrue(service.sepayIpn(callback(second)));
        var extra=sagas.findByProviderAndTransactionNo("SEPAY",second).orElseThrow();
        assertEquals(MembershipSaga.State.REFUND_PENDING,extra.getState());
        assertEquals(MembershipSaga.State.COMPENSATED,coordinator.confirmRefund(extra.getId(),"receipt","admin").getState());
        assertEquals(1,memberships.count());
        assertEquals(1,overpayments.count());
        assertEquals(2,outbox.count());
    }

    @Test void recoversLostReservationWithoutASecondCallback() {
        doThrow(new IllegalStateException("response lost")).doNothing().when(chain).settle(any());
        assertThrows(IllegalStateException.class, () -> service.sepayIpn(callback("retry")));
        var pending=sagas.findAll().getFirst();
        assertEquals(MembershipSaga.State.VERIFIED,pending.getState());
        assertEquals(1,pending.getAttempts());
        assertThrows(com.hs.common.advice.entity.AppException.class, () -> service.cancel(order.getOwnerId(),order.getId()));
        assertThrows(com.hs.common.advice.entity.AppException.class, () -> service.addonCheckout(order.getOwnerId(),1,MembershipOrder.Provider.SEPAY,false));
        assertEquals(0,memberships.count());
        jdbc.update("update membership_payment_sagas set next_attempt_at=now()-interval '1 minute'");
        coordinator.recover();
        assertEquals(MembershipSaga.State.COMPLETED,sagas.findById(pending.getId()).orElseThrow().getState());
        assertTrue(service.sepayIpn(callback("retry")));
        assertEquals(1,memberships.count());
        assertEquals(1,outbox.count());
        verify(chain,times(2)).settle(argThat(c -> c.state().equals("RESERVED") && c.id().equals(pending.getId())));
    }

    @Test void exhaustedProviderRetriesStayRecoverableByAdmin() {
        doThrow(new IllegalStateException("offline")).when(chain).settle(any());
        assertThrows(IllegalStateException.class, () -> service.sepayIpn(callback("wait")));
        for(int i=1;i<8;i++){
            jdbc.update("update membership_payment_sagas set next_attempt_at=now()-interval '1 minute'");
            coordinator.recover();
        }
        var row=sagas.findAll().getFirst();
        assertEquals(8,row.getAttempts());
        assertNull(row.getNextAttemptAt());
        coordinator.recover();
        verify(chain,times(8)).settle(any());
        assertEquals(0,overpayments.count());
        doNothing().when(chain).settle(any());
        assertEquals(MembershipSaga.State.COMPLETED,coordinator.retry(row.getId()).getState());
        assertEquals(1,memberships.count());
    }

    @Test void lostFinalAckDoesNotRegrantOrReportFailedPurchase() {
        doNothing().doThrow(new IllegalStateException("lost ack")).doNothing().when(chain).settle(any());
        assertTrue(service.sepayIpn(callback("tx")));
        var row=sagas.findAll().getFirst();
        assertEquals(MembershipSaga.State.ACTIVATED,row.getState());
        assertEquals(MembershipOrder.Status.PAID,orders.findById(order.getId()).orElseThrow().getStatus());
        assertEquals(MembershipSaga.State.COMPLETED,coordinator.retry(row.getId()).getState());
        assertEquals(1,memberships.count());
        assertEquals(1,outbox.count());
    }

    @Test void secondPaymentRequiresManualRefundAndCannotRefundTwice() {
        service.sepayIpn(callback("one"));
        var paid=sagas.findAll().getFirst();
        assertThrows(com.hs.common.advice.entity.AppException.class,
                () -> coordinator.confirmRefund(paid.getId(),"reference","admin"));
        service.sepayIpn(callback("two"));
        var extra=sagas.findByProviderAndTransactionNo("SEPAY","two").orElseThrow();
        assertEquals(MembershipSaga.State.REFUND_PENDING,extra.getState());
        doThrow(new IllegalStateException("offline")).doNothing().when(chain).settle(any());
        assertEquals(MembershipSaga.State.REFUND_RECORDED,coordinator.confirmRefund(extra.getId(),"reference","admin").getState());
        assertEquals(MembershipSaga.State.COMPENSATED,coordinator.confirmRefund(extra.getId(),"reference","other").getState());
        assertThrows(com.hs.common.advice.entity.AppException.class,
                () -> coordinator.confirmRefund(extra.getId(),"different","admin"));
        var refund=overpayments.findAll().getFirst();
        assertEquals("admin",refund.getRefundedBy());
        assertEquals(MembershipOverpayment.Status.REFUNDED,refund.getStatus());
        assertEquals(1,memberships.count());
        assertEquals(1,overpayments.count());
        assertEquals(2,outbox.count());
    }

    @Test void checkoutProviderOutageRollsBackOrderReplacement() {
        var original=order.getId();
        when(chain.checkout(anyString(),anyInt(),anyString()))
                .thenThrow(new com.hs.common.advice.entity.AppException(
                        com.hs.payment.advice.PaymentErrorCode.MEMBERSHIP_GATEWAY_UNAVAILABLE));
        assertThrows(com.hs.common.advice.entity.AppException.class,
                () -> service.addonCheckout(order.getOwnerId(),1,MembershipOrder.Provider.SEPAY,false));
        verify(chain).checkout(anyString(),anyInt(),anyString());
        assertEquals(1,orders.count());
        assertEquals(MembershipOrder.Status.PENDING,orders.findById(original).orElseThrow().getStatus());
        assertEquals(0,events.count());
        assertEquals(0,outbox.count());
    }
    @Test void membershipExpiryQuerySkipsReplacedAndAddonRowsAndNotifiesAgainWhenEndMoves() {
        var now=Instant.parse("2026-11-17T00:00:00Z");var soon=now.plusSeconds(3*86400);var page=org.springframework.data.domain.PageRequest.of(0,100);
        var replaced=memberships.saveAndFlush(row(MembershipKind.PLAN,MembershipTier.STARTER,now));
        var current=memberships.saveAndFlush(row(MembershipKind.PLAN,MembershipTier.PRO,now.plusSeconds(3600)));
        memberships.saveAndFlush(row(MembershipKind.ADDON,null,now.plusSeconds(60)));
        assertEquals(List.of(order.getOwnerId()),memberships.findExpiryNoticeOwnerIds(now,soon,now.minusSeconds(7*86400L),"",page));
        assertEquals(List.of(current.getId()),memberships.findExpiryNotices(order.getOwnerId(),now,soon,now.minusSeconds(7*86400L)).stream().map(MembershipPeriod::getId).toList());
        assertNotEquals(replaced.getId(),current.getId());
        assertEquals(List.of(current.getId()),memberships.findActivePaid(order.getOwnerId(),now).stream().map(MembershipPeriod::getId).toList());
        assertEquals(1,memberships.findActiveAddons(order.getOwnerId(),now).size());
        current.setExpiryReminderFor(current.getEndAt());current=memberships.saveAndFlush(current);
        assertTrue(memberships.findExpiryNoticeOwnerIds(now,soon,now.minusSeconds(7*86400L),"",page).isEmpty());
        var expiry=current.getEndAt();assertEquals(List.of(order.getOwnerId()),memberships.findExpiryNoticeOwnerIds(expiry,expiry.plusSeconds(3*86400),expiry.minusSeconds(7*86400L),"",page));
        current.setExpiredNoticeFor(expiry);current=memberships.saveAndFlush(current);
        assertTrue(memberships.findExpiryNoticeOwnerIds(expiry,expiry.plusSeconds(3*86400),expiry.minusSeconds(7*86400L),"",page).isEmpty());
        current.setEndAt(now.plusSeconds(30*86400L));memberships.saveAndFlush(current);
        assertEquals(List.of(order.getOwnerId()),memberships.findExpiryNoticeOwnerIds(now.plusSeconds(28*86400L),now.plusSeconds(31*86400L),now.plusSeconds(21*86400L),"",page));
    }
    MembershipPeriod row(MembershipKind kind,MembershipTier tier,Instant end){
        var p=new MembershipPeriod();p.setOwnerId(order.getOwnerId());p.setKind(kind);p.setTier(tier);
        p.setStartAt(end.minusSeconds(30*86400L));p.setEndAt(end);p.setQuota(1);return p;
    }
    @Test void businessActivationOrderAndNoticeCommitOnceAndSecondPaymentCreatesOneExtraOrder(){
        service.sepayIpn(callback("first"));service.sepayIpn(callback("first"));
        assertEquals(MembershipOrder.Status.PAID,orders.findById(order.getId()).orElseThrow().getStatus());
        assertEquals(MembershipTier.STARTER,memberships.findActivePaid(order.getOwnerId(),Instant.now()).getFirst().getTier());assertEquals(1,outbox.count());
        service.sepayIpn(callback("second"));service.sepayIpn(callback("second"));
        assertEquals(MembershipOrder.Status.PAID,orders.findById(order.getId()).orElseThrow().getStatus());assertEquals(2,outbox.count());assertEquals(1,orders.count());assertEquals(1,overpayments.count());
    }
    @Test void storageReceiptBelongsToOneSagaAndCannotChangeFinancialOutcome() {
        service.sepayIpn(callback("first"));
        service.sepayIpn(callback("extra"));
        var first = sagas.findByProviderAndTransactionNo("SEPAY", "first").orElseThrow();
        var extra = sagas.findByProviderAndTransactionNo("SEPAY", "extra").orElseThrow();
        var event = first.getNotificationEventId();
        assertNotNull(event);
        assertNotNull(extra.getNotificationEventId());
        assertNotEquals(event, extra.getNotificationEventId());
        assertEquals(Set.of(event, extra.getNotificationEventId()),
                outbox.findAll().stream().map(MembershipNotificationOutbox::getEventId).collect(java.util.stream.Collectors.toSet()));
        assertEquals(0, sagas.acknowledgeNotification(event, first.getOrderId(), "another-owner"));
        assertEquals(0, sagas.acknowledgeNotification(event, "another-order", first.getOwnerId()));
        assertEquals(1, sagas.acknowledgeNotification(event, first.getOrderId(), first.getOwnerId()));
        var stored = sagas.findById(first.getId()).orElseThrow().getNotificationStoredAt();
        assertNotNull(stored);
        assertEquals(0, sagas.acknowledgeNotification(event, first.getOrderId(), first.getOwnerId()));
        var result = sagas.findById(first.getId()).orElseThrow();
        assertEquals(stored, result.getNotificationStoredAt());
        assertEquals(MembershipSaga.State.COMPLETED, result.getState());
        assertEquals(first.getUpdatedAt(), result.getUpdatedAt());
        assertNull(sagas.findById(extra.getId()).orElseThrow().getNotificationStoredAt());
        assertEquals(1, sagas.acknowledgeNotification(extra.getNotificationEventId(), extra.getOrderId(), extra.getOwnerId()));
        assertEquals(MembershipSaga.State.REFUND_PENDING, sagas.findById(extra.getId()).orElseThrow().getState());
        assertEquals(1, memberships.count());
        assertEquals(2, outbox.count());
    }

    @Test void failedOutboxWriteRollsBackActivationOrderAndNotice(){
        MembershipNotificationWriter target=org.springframework.test.util.AopTestUtils.getUltimateTargetObject(writer);
        doAnswer(call->{call.callRealMethod();throw new IllegalStateException("test after enqueue");})
            .when(target).enqueueTransition(any(),any());
        assertThrows(IllegalStateException.class,()->service.sepayIpn(callback("first")));
        assertEquals(MembershipOrder.Status.PENDING,orders.findById(order.getId()).orElseThrow().getStatus());
        assertEquals(0,memberships.count());assertEquals(0,outbox.count());
    }
    @Test void parallelDuplicateCallbacksDoNotReactivateOrNotifyTwice() throws Exception{
        var ready=new CountDownLatch(2);var go=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            Callable<Boolean> call=()->{ready.countDown();assertTrue(go.await(10,TimeUnit.SECONDS));return service.sepayIpn(callback("same"));};
            var a=pool.submit(call);var b=pool.submit(call);assertTrue(ready.await(10,TimeUnit.SECONDS));go.countDown();
            assertTrue(a.get(15,TimeUnit.SECONDS));assertTrue(b.get(15,TimeUnit.SECONDS));
        }
        assertEquals(MembershipOrder.Status.PAID,orders.findById(order.getId()).orElseThrow().getStatus());assertEquals(1,outbox.count());
    }
    @Test void cancelRacingVerifiedPaymentCannotOverwriteItsCommittedOutcome() throws Exception{
        var go=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var ipn=pool.submit(()->{assertTrue(go.await(10,TimeUnit.SECONDS));return service.sepayIpn(callback("paid-race"));});
            var cancel=pool.submit(()->{assertTrue(go.await(10,TimeUnit.SECONDS));return service.cancel(order.getOwnerId(),order.getId());});
            go.countDown();assertTrue(ipn.get(15,TimeUnit.SECONDS));
            try { cancel.get(15,TimeUnit.SECONDS); }
            catch (ExecutionException blocked) {
                var cause=assertInstanceOf(com.hs.common.advice.entity.AppException.class,blocked.getCause());
                assertEquals(com.hs.payment.advice.PaymentErrorCode.MEMBERSHIP_PAYMENT_PROCESSING.getCode(),cause.getCode());
            }
        }
        var status=orders.findById(order.getId()).orElseThrow().getStatus();
        assertEquals(MembershipOrder.Status.PAID,status);
        assertEquals(1,outbox.count());
        assertTrue(outbox.findAll().getFirst().getPayload().contains("MEMBERSHIP_ACTIVATED"));
    }
    EthPaymentQuote ethFixture(){
        order.setProvider(MembershipOrder.Provider.ETH);orders.saveAndFlush(order);
        var q=new EthPaymentQuote();q.setPaymentId("0x"+"1".repeat(64));q.setOrderId(order.getId());
        q.setPayerWallet("0x"+"a".repeat(40));q.setRecipientWallet("0x"+"b".repeat(40));q.setContractAddress("0x"+"c".repeat(40));
        q.setAmountVnd(java.math.BigDecimal.valueOf(49000));q.setEthVnd(java.math.BigDecimal.valueOf(80000000));q.setAmountWei("1000000000000");
        q.setPriceUpdatedAt(Instant.now());q.setExpiresAt(Instant.now().plusSeconds(900));q.setSignature("0x"+"2".repeat(130));return quotes.saveAndFlush(q);
    }
    @Test void concurrentVerifiedEthSettlementsCommitOnlyOneActivationAndOneNotice() throws Exception{
        var q=ethFixture();String hash="0x"+"d".repeat(64);var bothVerified=new CountDownLatch(2);Instant mined=Instant.now();
        when(chain.verify(any(),eq(hash))).thenAnswer(call->{bothVerified.countDown();assertTrue(bothVerified.await(10,TimeUnit.SECONDS));return mined;});
        var request=new EthPaymentDtos.Settle(q.getPaymentId(),hash);
        try(var pool=Executors.newFixedThreadPool(2)){
            Callable<MembershipCheckoutService.OrderView> call=()->eth.settle(order.getId(),order.getOwnerId(),request);
            var a=pool.submit(call);var b=pool.submit(call);assertEquals("PAID",a.get(20,TimeUnit.SECONDS).status());assertEquals("PAID",b.get(20,TimeUnit.SECONDS).status());
        }
        assertEquals(1,outbox.count());assertEquals(hash,quotes.findById(q.getPaymentId()).orElseThrow().getTransactionHash());
        assertEquals(MembershipTier.STARTER,memberships.findActivePaid(order.getOwnerId(),Instant.now()).getFirst().getTier());
    }
    @Test void ethFailureAfterNotificationInsertRollsBackQuoteOrderAndPlan(){
        var q=ethFixture();String hash="0x"+"e".repeat(64);when(chain.verify(any(),eq(hash))).thenReturn(Instant.now());
        MembershipNotificationWriter target=org.springframework.test.util.AopTestUtils.getUltimateTargetObject(writer);
        doAnswer(call->{call.callRealMethod();throw new IllegalStateException("test after ETH enqueue");}).when(target).enqueueTransition(any(),any());
        assertThrows(IllegalStateException.class,()->eth.settle(order.getId(),order.getOwnerId(),new EthPaymentDtos.Settle(q.getPaymentId(),hash)));
        assertEquals(MembershipOrder.Status.PENDING,orders.findById(order.getId()).orElseThrow().getStatus());
        assertNull(quotes.findById(q.getPaymentId()).orElseThrow().getConfirmedAt());assertEquals(0,memberships.count());assertEquals(0,outbox.count());
    }
    @Test void latePaymentActivatesAndWriterRequiresTransaction(){
        assertThrows(IllegalTransactionStateException.class,()->writer.enqueueTransition(order,MembershipOrder.Status.PENDING));
        order.setExpiresAt(Instant.now().minusSeconds(1));orders.saveAndFlush(order);service.sepayIpn(callback("late"));
        assertEquals(MembershipOrder.Status.PAID,orders.findById(order.getId()).orElseThrow().getStatus());
        assertEquals(1,memberships.count());assertEquals(1,outbox.count());
    }
    @Test void concurrentCheckoutsReturnOneSharedPendingOrder() throws Exception{
        when(chain.checkout(anyString(),eq(16000),anyString())).thenAnswer(call ->
                new PaymentProviderClient.Form("https://example.invalid/pay",
                        Map.of("order_invoice_number",call.getArgument(0,String.class),"order_amount","16000","signature","test")));

        var go=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(4)){
            var calls=new java.util.ArrayList<Future<MembershipCheckoutService.Checkout>>();
            for(int i=0;i<4;i++)calls.add(pool.submit(()->{assertTrue(go.await(10,TimeUnit.SECONDS));return service.addonCheckout(order.getOwnerId(),2,MembershipOrder.Provider.SEPAY, false);}));
            go.countDown();var ids=new java.util.HashSet<String>();for(var c:calls)ids.add(c.get(20,TimeUnit.SECONDS).orderId());
            assertEquals(1,ids.size());
        }
        assertEquals(1,orders.findByOwnerIdAndStatus(order.getOwnerId(),MembershipOrder.Status.PENDING).size());
        assertEquals(MembershipOrder.Status.CANCELLED,orders.findById(order.getId()).orElseThrow().getStatus());
    }
    @SuppressWarnings("unchecked") KafkaTemplate<String,String> kafka(){return mock(KafkaTemplate.class);}
    @Test void kafkaFailureKeepsImmutableOrderedEventsForRetry(){
        service.sepayIpn(callback("first"));service.sepayIpn(callback("second"));
        var rows=outbox.findAll().stream().sorted(Comparator.comparing(MembershipNotificationOutbox::getId)).toList();var kafka=kafka();
        when(kafka.send(anyString(),anyString(),anyString())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("test broker")));
        new MembershipNotificationPublisher(jdbc,kafka,manager).publishPending();assertEquals(2,pending());
        verify(kafka).send(rows.getFirst().getTopic(),order.getId(),rows.getFirst().getPayload());clearInvocations(kafka);
        when(kafka.send(anyString(),anyString(),anyString())).thenReturn(CompletableFuture.completedFuture(null));
        new MembershipNotificationPublisher(jdbc,kafka,manager).publishPending();assertEquals(0,pending());
        var sequence=inOrder(kafka);for(var row:rows)sequence.verify(kafka).send(row.getTopic(),order.getId(),row.getPayload());
    }
    @Test void brokerAckBeforeDbFailureReplaysSameEvent(){
        service.sepayIpn(callback("first"));var row=outbox.findAll().getFirst();var kafka=kafka();
        when(kafka.send(anyString(),anyString(),anyString())).thenReturn(CompletableFuture.completedFuture(null));
        var failing=spy(jdbc);doThrow(new IllegalStateException("test after ack")).when(failing)
            .update("UPDATE membership_notification_outbox SET sent_at = CURRENT_TIMESTAMP WHERE id = ?",row.getId());
        new MembershipNotificationPublisher(failing,kafka,manager).publishPending();assertEquals(1,pending());
        new MembershipNotificationPublisher(jdbc,kafka,manager).publishPending();assertEquals(0,pending());
        verify(kafka,times(2)).send(row.getTopic(),order.getId(),row.getPayload());
    }
    long pending(){return jdbc.queryForObject("SELECT COUNT(*) FROM membership_notification_outbox WHERE sent_at IS NULL",Long.class);}
}
