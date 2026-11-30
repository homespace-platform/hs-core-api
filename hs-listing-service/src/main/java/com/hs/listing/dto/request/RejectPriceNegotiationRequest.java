package com.hs.listing.dto.request;

import jakarta.validation.constraints.Size;

public record RejectPriceNegotiationRequest(
        @Size(max = 500, message = "reason cannot exceed 500 characters")
        String reason
) {}
