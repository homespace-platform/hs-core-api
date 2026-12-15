package com.hs.api.controller.internal;

import com.hs.payment.membership.MembershipSagaRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/** Restricted by UserContextFilter. A storage receipt never changes payment or refund state. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/internal/membership-notifications")
public class MembershipNotificationInternalController {
    private final MembershipSagaRepository sagas;

    public record Receipt(@NotBlank @Size(max = 36) String eventId,
                          @NotBlank @Size(max = 32) String orderId,
                          @NotBlank @Size(max = 36) String recipientId) {}

    @PostMapping("/stored")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void stored(@Valid @RequestBody Receipt receipt) {
        // Replays and events predating tracking are harmless. Never disclose whether an ID exists.
        sagas.acknowledgeNotification(receipt.eventId(), receipt.orderId(), receipt.recipientId());
    }
}
