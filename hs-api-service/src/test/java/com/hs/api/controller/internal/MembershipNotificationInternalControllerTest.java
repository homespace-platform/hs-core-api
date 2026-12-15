package com.hs.api.controller.internal;

import com.hs.api.filter.UserContextFilter;
import com.hs.payment.membership.MembershipSagaRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MembershipNotificationInternalControllerTest {
    @Test void onlyTrustedValidStorageReceiptsReachTheRepository() throws Exception {
        var sagas = mock(MembershipSagaRepository.class);
        var mvc = MockMvcBuilders.standaloneSetup(new MembershipNotificationInternalController(sagas))
                .addFilters(new UserContextFilter("local-test")).build();
        String endpoint = "/internal/membership-notifications/stored";
        String body = """
                {"eventId":"event","recipientId":"recipient","orderId":"order"}
                """;
        mvc.perform(post(endpoint).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(endpoint).header("X-Internal-Secret","incorrect").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(endpoint).header("X-Internal-Secret","local-test").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(sagas);
        mvc.perform(post(endpoint).header("X-Internal-Secret","local-test").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNoContent());
        verify(sagas).acknowledgeNotification("event", "order", "recipient");
    }
}
