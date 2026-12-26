package com.laimory.server.payment.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record PlayPurchaseRequest(@NotBlank @Size(max = 4096) String purchaseToken) {
    @Override
    public String toString() {
        return "PlayPurchaseRequest[masked]";
    }
}
