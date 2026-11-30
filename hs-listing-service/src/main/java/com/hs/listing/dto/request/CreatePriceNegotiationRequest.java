package com.hs.listing.dto.request;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;

public record CreatePriceNegotiationRequest(
        @NotBlank(message = "listingId is required")
        String listingId,

        @NotNull(message = "proposedAmount is required")
        @DecimalMin(value = "0.01", message = "proposedAmount must be positive")
        BigDecimal proposedAmount,

        @Size(max = 300, message = "message cannot exceed 300 characters")
        String message
) {}
