package com.laimory.server.payment.controller;

import com.laimory.server.common.ApiResponse;
import com.laimory.server.payment.dto.CreditStore;
import com.laimory.server.payment.dto.PlayPurchaseRequest;
import com.laimory.server.payment.dto.PlayPurchaseResponse;
import com.laimory.server.payment.service.CreditStoreService;
import com.laimory.server.payment.service.PlayPaymentService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.play.enabled", havingValue = "true")
public class PlayController implements PlayApi {
    private final CreditStoreService stores;
    private final PlayPaymentService payments;

    @Override
    public ResponseEntity<ApiResponse<CreditStore>> store(String applicationVersion, UUID subjectId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(stores.store(applicationVersion, subjectId)));
    }

    @Override
    public ResponseEntity<ApiResponse<PlayPurchaseResponse>> purchase(String applicationVersion, UUID subjectId,
                                                                     PlayPurchaseRequest request) {
        return ResponseEntity.ok(ApiResponse.success(payments.verify(applicationVersion, subjectId, request.purchaseToken())));
    }
}
