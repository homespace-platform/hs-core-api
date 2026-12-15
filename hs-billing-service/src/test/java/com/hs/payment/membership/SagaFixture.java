package com.hs.payment.membership;

import com.hs.listing.membership.MembershipService;
import com.hs.payment.repository.EthPaymentQuoteRepository;
import com.hs.payment.service.PaymentProviderClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.HashMap;
import java.util.Optional;
import static org.mockito.Mockito.*;

public final class SagaFixture {
    private SagaFixture() {}

    public static MembershipSagaOrchestrator create(MembershipOrderRepository orders, MembershipService memberships,
            EthPaymentQuoteRepository quotes, PaymentProviderClient client, MembershipPaymentApplier applier) {
        var rows = new HashMap<String, MembershipSaga>();
        var sagas = mock(MembershipSagaRepository.class);
        doAnswer(call -> {
            MembershipSaga s = call.getArgument(0);
            rows.putIfAbsent(s.getProvider()+":"+s.getTransactionNo(),s);
            return null;
        }).when(sagas).start(any());
        when(sagas.findByProviderAndTransactionNo(anyString(),anyString())).thenAnswer(call ->
                Optional.ofNullable(rows.get(call.getArgument(0)+":"+call.getArgument(1))));
        when(sagas.lockById(anyString())).thenAnswer(call ->
                rows.values().stream().filter(s -> s.getId().equals(call.getArgument(0))).findFirst());
        return new MembershipSagaOrchestrator(sagas,orders,mock(MembershipOverpaymentRepository.class),
                quotes,memberships,applier,client,new TransactionTemplate(mock(PlatformTransactionManager.class)));
    }
}
