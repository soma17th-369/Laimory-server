package com.laimory.server.payment.google;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.laimory.server.common.error.BusinessException;
import java.time.Instant;
import java.util.Date;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class GooglePlayClientTest {
    private static final String BASE = "https://example.com/applications/test.app";
    private MockRestServiceServer server;
    private GooglePlayClient google;

    @BeforeEach
    void prepare() {
        var builder = RestClient.builder().baseUrl(BASE);
        server = MockRestServiceServer.bindTo(builder).build();
        var credentials = GoogleCredentials.create(new AccessToken("fixture", Date.from(Instant.now().plusSeconds(3600))));
        google = new GooglePlayClient(builder.build(), credentials);
    }

    @Test
    void readsV2OfferAndTestContextAndUsesConsumeAndRevokeEndpoints() {
        server.expect(requestTo(BASE + "/purchases/productsv2/tokens/fixture")).andExpect(header("Authorization", "Bearer fixture"))
                .andRespond(withSuccess("""
                        {"purchaseStateContext":{"purchaseState":"PURCHASED"},"obfuscatedExternalAccountId":"opaque",
                        "testPurchaseContext":{},"orderId":"order","purchaseCompletionTime":"2026-09-01T01:02:03Z",
                        "productLineItem":[{"productId":"credit_1","productOfferDetails":{"quantity":1,
                        "purchaseOptionId":"buy","consumptionState":"CONSUMPTION_STATE_YET_TO_BE_CONSUMED"}}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/purchases/products/credit_1/tokens/fixture:consume"))
                .andExpect(method(HttpMethod.POST)).andRespond(withSuccess());
        server.expect(requestTo(BASE + "/orders/order:refund?revoke=true")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess());
        var result = google.purchase("fixture");
        assertThat(result.test()).isTrue();
        assertThat(result.account()).isEqualTo("opaque");
        assertThat(result.option()).isEqualTo("buy");
        assertThat(result.consumed()).isFalse();
        google.consume(result.product(), "fixture");
        google.refund(result.order());
        server.verify();
    }

    @Test
    void pagesVoidedOneTimePurchasesAndSuppressesSensitiveErrorBodies() {
        server.expect(requestTo(BASE + "/purchases/voidedpurchases?type=0&includeQuantityBasedPartialRefund=false&token=next"))
                .andRespond(withSuccess("""
                        {"voidedPurchases":[{"purchaseToken":"refund"}],"tokenPagination":{"nextPageToken":"more"}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/purchases/productsv2/tokens/fixture"))
                .andRespond(withServerError().body("private response"));
        var page = google.voided("next");
        assertThat(page.tokens()).containsExactly("refund");
        assertThat(page.nextPage()).isEqualTo("more");
        assertThatThrownBy(() -> google.purchase("fixture")).isInstanceOf(BusinessException.class)
                .hasMessage("PLAY_UNAVAILABLE").hasNoCause();
        server.verify();
    }
}
