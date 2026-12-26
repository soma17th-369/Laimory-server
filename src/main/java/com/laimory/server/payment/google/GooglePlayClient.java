package com.laimory.server.payment.google;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.auth.oauth2.GoogleCredentials;
import com.laimory.server.common.error.BusinessException;
import com.laimory.server.common.error.ExceptionType;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Objects;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/** 토큰이 포함된 URL, HTTP 응답 원문과 인증 오류는 로그·예외로 전파하지 않는다. */
public final class GooglePlayClient implements PlayClient {

    private final RestClient http;
    private final GoogleCredentials credentials;

    public GooglePlayClient(RestClient http, GoogleCredentials credentials) {
        this.http = http;
        this.credentials = credentials;
    }

    @Override
    public Purchase purchase(String token) {
        var result = request(HttpMethod.GET, "/purchases/productsv2/tokens/{token}", token);
        try {
            State state = State.valueOf(result.path("purchaseStateContext").path("purchaseState").asText());
            String account = result.path("obfuscatedExternalAccountId").asText(null);
            String order = result.path("orderId").asText(null);
            if (order != null && order.isBlank()) {
                order = null;
            }
            boolean test = result.hasNonNull("testPurchaseContext");
            if (state != State.PURCHASED) {
                return new Purchase(state, account, null, null, null, 0, false, test, order, null);
            }
            var items = result.path("productLineItem");
            if (!items.isArray() || items.size() != 1) {
                throw unavailable();
            }
            var item = items.get(0);
            var offer = item.path("productOfferDetails");
            boolean consumed = switch (offer.path("consumptionState").asText()) {
                case "CONSUMPTION_STATE_CONSUMED" -> true;
                case "CONSUMPTION_STATE_YET_TO_BE_CONSUMED" -> false;
                default -> throw unavailable();
            };
            if (item.path("productId").asText("").isBlank() || offer.path("quantity").asInt() < 1) {
                throw unavailable();
            }
            return new Purchase(state, account, item.path("productId").asText(),
                    offer.path("purchaseOptionId").asText(null), offer.path("offerId").asText(null),
                    offer.path("quantity").asInt(), consumed, test, order,
                    Instant.parse(result.path("purchaseCompletionTime").asText()));
        } catch (RuntimeException invalidResponse) {
            throw unavailable();
        }
    }

    @Override
    public void consume(String productId, String token) {
        request(HttpMethod.POST, "/purchases/products/{product}/tokens/{token}:consume", productId, token);
    }

    @Override
    public void refund(String orderId) {
        request(HttpMethod.POST, "/orders/{order}:refund?revoke=true", orderId);
    }

    @Override
    public VoidedPage voided(String pageToken) {
        String path = "/purchases/voidedpurchases?type=0&includeQuantityBasedPartialRefund=false";
        var result = pageToken == null ? request(HttpMethod.GET, path)
                : request(HttpMethod.GET, path + "&token={page}", pageToken);
        var tokens = new ArrayList<String>();
        for (var row : result.path("voidedPurchases")) {
            String token = row.path("purchaseToken").asText("");
            if (token.isBlank()) {
                throw unavailable();
            }
            tokens.add(token);
        }
        return new VoidedPage(tokens, result.path("tokenPagination").path("nextPageToken").asText(null));
    }

    private JsonNode request(HttpMethod method, String path, Object... variables) {
        try {
            credentials.refreshIfExpired();
            var response = http.method(method).uri(path, variables)
                    .headers(headers -> headers.setBearerAuth(credentials.getAccessToken().getTokenValue()))
                    .retrieve();
            if (method == HttpMethod.POST) {
                response.toBodilessEntity();
                return null;
            }
            return Objects.requireNonNull(response.body(JsonNode.class));
        } catch (RestClientResponseException e) {
            if (path.startsWith("/purchases/productsv2/") &&
                    (e.getStatusCode().value() == 400 || e.getStatusCode().value() == 404
                            || e.getStatusCode().value() == 410)) {
                throw new BusinessException(ExceptionType.PLAY_INVALID);
            }
            throw unavailable();
        } catch (IOException | RuntimeException e) {
            throw unavailable();
        }
    }

    private static BusinessException unavailable() {
        return new BusinessException(ExceptionType.PLAY_UNAVAILABLE);
    }
}
