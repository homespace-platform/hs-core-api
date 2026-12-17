package com.hs.api.controller.user;

import com.hs.api.otp.OtpPurpose;
import com.hs.api.otp.OtpService;
import com.hs.user.dto.response.KycVerifiedDetailsResponse;
import com.hs.user.service.KycService;
import com.hs.user.utils.CurrentUserUtils;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class KycControllerDetailsTest {
    @Test void detailsAlwaysUseTheAuthenticatedUser() throws Exception {
        var kyc=mock(KycService.class);
        var actor=mock(CurrentUserUtils.class);
        when(actor.getCurrentUserId()).thenReturn("alice");
        var mvc=MockMvcBuilders.standaloneSetup(new KycController(kyc,actor,mock(OtpService.class))).build();
        assertEquals(200,mvc.perform(get("/users/me/kyc/details").param("userId","bob"))
                .andReturn().getResponse().getStatus());
        verify(kyc).getVerifiedDetails("alice");
        verifyNoMoreInteractions(kyc);
    }

    @Test void personalFieldsAreMaskedUntilTheOtpGrantIsValid() throws Exception {
        var kyc=mock(KycService.class);
        var actor=mock(CurrentUserUtils.class);
        var otp=mock(OtpService.class);
        when(actor.getCurrentUserId()).thenReturn("alice");
        when(kyc.getVerifiedDetails("alice")).thenReturn(new KycVerifiedDetailsResponse("075204022672","NGUYEN VAN A",
                null,null,null,null,null,null,99.0,true,true,true,true,true,true,true,true,true,true,true,true,true));
        when(otp.hasGrant("alice",OtpPurpose.VIEW_SENSITIVE_INFO,"good")).thenReturn(true);
        var mvc=MockMvcBuilders.standaloneSetup(new KycController(kyc,actor,otp)).build();

        var locked=mvc.perform(get("/users/me/kyc/details")).andReturn().getResponse().getContentAsString();
        assertEquals(false,locked.contains("075204022672"));
        assertEquals(true,locked.contains("075••••••672")||locked.contains("075\\u2022"));
        var open=mvc.perform(get("/users/me/kyc/details").header("X-Otp-Grant","good")).andReturn().getResponse().getContentAsString();
        assertEquals(true,open.contains("075204022672"));
    }
}
