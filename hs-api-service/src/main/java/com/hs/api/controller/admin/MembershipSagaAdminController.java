package com.hs.api.controller.admin;

import com.hs.common.advice.entity.AppException;
import com.hs.common.advice.entity.enums.ErrorCode;
import com.hs.common.context.UserContextHolder;
import com.hs.common.dto.ApiResponse;
import com.hs.payment.membership.MembershipSaga;
import com.hs.payment.membership.MembershipSagaOrchestrator;
import com.hs.payment.membership.MembershipSagaRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping({"/admin/membership-sagas", "/api/v1/admin/membership-sagas"})
@PreAuthorize("hasAuthority('ADMIN') and hasAuthority('MEMBERSHIP_SETTLEMENT_MANAGE')")
@RequiredArgsConstructor
public class MembershipSagaAdminController {
    private final MembershipSagaRepository sagas;
    private final MembershipSagaOrchestrator orchestrator;

    @GetMapping
    public ApiResponse<List<MembershipSaga>> list(@RequestParam MembershipSaga.State state,
                                                  @RequestParam(defaultValue = "0") int page) {
        return ApiResponse.<List<MembershipSaga>>builder()
                .result(sagas.findByStateOrderByUpdatedAtDesc(state, PageRequest.of(Math.max(page, 0), 50))).build();
    }

    @PostMapping("/{id}/retry")
    public ApiResponse<MembershipSaga> retry(@PathVariable String id) {
        return ApiResponse.<MembershipSaga>builder().result(orchestrator.retry(id)).build();
    }

    public record Refund(@NotBlank @Size(max = 100) String reference) {}

    @PostMapping("/{id}/confirm-refund")
    public ApiResponse<MembershipSaga> confirmRefund(@PathVariable String id, @Valid @RequestBody Refund request) {
        var actor = UserContextHolder.get();
        if (actor == null || actor.userId() == null || actor.userId().isBlank())
            throw new AppException(ErrorCode.UNAUTHENTICATED);
        return ApiResponse.<MembershipSaga>builder()
                .result(orchestrator.confirmRefund(id, request.reference().strip(), actor.userId())).build();
    }
}
