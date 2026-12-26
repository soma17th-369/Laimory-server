package com.laimory.server.payment.dto;

public record PlayPurchaseResponse(String productId, int baseCredits, int bonusCredits, int grantedCredits,
                                   int remainingCredits, boolean alreadyGranted) {}
