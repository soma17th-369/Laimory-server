package com.laimory.server.payment.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.laimory.server.common.ApiUrls;
import com.laimory.server.payment.google.PlayPushVerifier;
import com.laimory.server.payment.service.PlayPaymentService;
import java.io.IOException;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.util.Assert;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "app.play.enabled", havingValue = "true")
public class PlayNotificationController {
    private final PlayPushVerifier verifier;
    private final PlayPaymentService payments;
    private final ObjectMapper mapper;
    private final String subscription;
    private final String packageName;

    public PlayNotificationController(PlayPushVerifier verifier, PlayPaymentService payments, ObjectMapper mapper,
                                      @Value("${app.play.push-subscription}") String subscription,
                                      @Value("${app.play.package-name}") String packageName) {
        Assert.hasText(subscription, "Play push subscription is required");
        this.verifier = verifier;
        this.payments = payments;
        this.mapper = mapper;
        this.subscription = subscription;
        this.packageName = packageName;
    }

    @PostMapping(ApiUrls.SERVER_API_URL + "/payments/google-play/notifications")
    public ResponseEntity<Void> receive(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                                        @RequestBody JsonNode envelope) {
        if (!verifier.accepts(auth)) {
            return ResponseEntity.status(401).build();
        }
        if (!subscription.equals(envelope.path("subscription").asText())) {
            return ResponseEntity.status(403).build();
        }
        JsonNode event;
        try {
            event = mapper.readTree(Base64.getDecoder().decode(envelope.path("message").path("data").asText()));
        } catch (IllegalArgumentException | IOException e) {
            return ResponseEntity.badRequest().build();
        }
        if (event == null || !packageName.equals(event.path("packageName").asText())) {
            return ResponseEntity.status(403).build();
        }
        var item = event.path("oneTimeProductNotification");
        var voided = event.path("voidedPurchaseNotification");
        int type = item.path("notificationType").asInt();
        boolean fullRefund = voided.path("productType").asInt() == 2 && voided.path("refundType").asInt() == 1;
        if (type == 1 || type == 2 || fullRefund) {
            String token = (fullRefund ? voided : item).path("purchaseToken").asText("");
            if (token.isBlank()) {
                return ResponseEntity.badRequest().build();
            }
            if (type == 1 && !fullRefund) {
                payments.purchased(token);
            } else {
                payments.canceled(token);
            }
        }
        return ResponseEntity.noContent().build();
    }
}
