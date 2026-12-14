package com.hs.api.controller.contract;

import com.hs.common.context.UserContextHolder;
import com.hs.common.advice.entity.AppException;
import com.hs.common.advice.entity.enums.ErrorCode;
import com.hs.common.dto.ApiResponse;
import com.hs.contract.service.LeaseManagementService;
import com.hs.contract.service.LeaseManagementService.*;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController @RequiredArgsConstructor
@RequestMapping({"/contracts/{id}/management","/api/v1/contracts/{id}/management"})
public class LeaseManagementController {
    private final LeaseManagementService service;

    private String actor() {
        var user = UserContextHolder.get();
        if (user == null || user.userId()==null || user.userId().isBlank()) throw new AppException(ErrorCode.UNAUTHENTICATED);
        return user.userId();
    }

    @GetMapping public ApiResponse<View> get(@PathVariable String id) {
        return ApiResponse.<View>builder().result(service.get(id, actor())).build();
    }
    @PostMapping("/{action}") public ApiResponse<View> act(@PathVariable String id, @PathVariable String action,
                                                          @Valid @RequestBody Change change) {
        return ApiResponse.<View>builder().result(service.act(id, actor(), action, change)).build();
    }
}
