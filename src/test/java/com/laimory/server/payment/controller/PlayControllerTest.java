package com.laimory.server.payment.controller;

import static com.laimory.server.testsupport.AuthTestSupport.authenticatedUser;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.laimory.server.common.error.BusinessException;
import com.laimory.server.common.error.ExceptionType;
import com.laimory.server.config.SecurityConfig;
import com.laimory.server.payment.dto.CreditStore;
import com.laimory.server.payment.dto.PlayPurchaseResponse;
import com.laimory.server.payment.google.PlayPushVerifier;
import com.laimory.server.payment.service.CreditStoreService;
import com.laimory.server.payment.service.PlayPaymentService;
import com.laimory.server.testsupport.AuthTestSupport;
import com.laimory.server.testsupport.TestSubjects;
import com.laimory.server.user.service.SubjectMappingService;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@WebMvcTest(controllers = {PlayController.class, PlayNotificationController.class}, properties = {
        "app.play.enabled=true", "app.play.push-subscription=expected", "app.play.package-name=app.test"})
@Import({SecurityConfig.class, AuthTestSupport.JwtTokensTestConfig.class})
class PlayControllerTest {
    private static final UUID OWNER = TestSubjects.id(7L);
    private static final String STORE = "/a/api/v1/credit/store";
    private static final String PAY = "/a/api/v1/payments/google-play";
    private static final String PUSH = "/s/api/v1/payments/google-play/notifications";
    private static final String PURCHASED = """
            {"packageName":"app.test","oneTimeProductNotification":{"notificationType":1,"purchaseToken":"fixture"}}
            """;
    @Autowired MockMvc mvc;
    @MockitoBean SubjectMappingService subjects;
    @MockitoBean CreditStoreService store;
    @MockitoBean PlayPaymentService payments;
    @MockitoBean PlayPushVerifier verifier;

    @BeforeEach
    void setup() {
        when(subjects.getRequired(7L)).thenReturn(OWNER);
        when(verifier.accepts("Bearer signed")).thenReturn(true);
    }

    @Test
    void requiresAppAuthenticationAndValidToken() throws Exception {
        mvc.perform(get(STORE)).andExpect(status().isUnauthorized());
        mvc.perform(post(PAY)).andExpect(status().isUnauthorized());
        mvc.perform(post(PAY).with(authenticatedUser(7L)).contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andExpect(status().isBadRequest());
        verifyNoInteractions(store, payments);
    }

    @Test
    void purchaseAcceptsTokenOnlyAndReturnsSignedBalance() throws Exception {
        when(payments.verify("v1", OWNER, "fixture"))
                .thenReturn(new PlayPurchaseResponse("credit_1", 1, 0, 1, -3, true));
        mvc.perform(post(PAY).with(authenticatedUser(7L)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"purchaseToken\":\"fixture\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.header.code").value(0))
                .andExpect(jsonPath("$.body.remainingCredits").value(-3))
                .andExpect(jsonPath("$.body.alreadyGranted").value(true));
    }

    @Test
    void storeIsNotCachedAndPreservesSections() throws Exception {
        when(store.store("v1", OWNER)).thenReturn(new CreditStore("상점", "opaque", List.of(
                new CreditStore.Section("balance", "BALANCE", new CreditStore.Balance("잔액", -10, 2), null))));
        mvc.perform(get(STORE).with(authenticatedUser(7L))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.body.obfuscatedAccountId").value("opaque"))
                .andExpect(jsonPath("$.body.sections[0].data.remainingCredits").value(-10));
    }

    private MockHttpServletRequestBuilder push(String subscription, String data) {
        String encoded = Base64.getEncoder().encodeToString(data.getBytes(StandardCharsets.UTF_8));
        return post(PUSH).contentType(MediaType.APPLICATION_JSON).content("""
                {"subscription":"%s","message":{"data":"%s"}}
                """.formatted(subscription, encoded));
    }

    @Test
    void rejectsUnauthenticatedPushWrongSubscriptionOrPackage() throws Exception {
        mvc.perform(push("expected", PURCHASED)).andExpect(status().isUnauthorized());
        mvc.perform(push("other", PURCHASED).header("Authorization", "Bearer signed")).andExpect(status().isForbidden());
        mvc.perform(push("expected", PURCHASED.replace("app.test", "other")).header("Authorization", "Bearer signed"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(payments);
    }

    @Test
    void routesPurchaseAndFullRefundWithoutAppJwt() throws Exception {
        mvc.perform(push("expected", PURCHASED).header("Authorization", "Bearer signed"))
                .andExpect(status().isNoContent());
        mvc.perform(push("expected", """
                {"packageName":"app.test","voidedPurchaseNotification":{
                  "productType":2,"refundType":1,"purchaseToken":"refund"}}
                """).header("Authorization", "Bearer signed")).andExpect(status().isNoContent());
        verify(payments).purchased("fixture");
        verify(payments).canceled("refund");
    }

    @Test
    void testAndPartialRefundAreAcknowledgedWithoutCreditsChanging() throws Exception {
        mvc.perform(push("expected", "{\"packageName\":\"app.test\",\"testNotification\":{}}")
                .header("Authorization", "Bearer signed")).andExpect(status().isNoContent());
        mvc.perform(push("expected", """
                {"packageName":"app.test","voidedPurchaseNotification":{
                  "productType":2,"refundType":2,"purchaseToken":"partial"}}
                """).header("Authorization", "Bearer signed")).andExpect(status().isNoContent());
        verifyNoInteractions(payments);
    }

    @Test
    void transientVerificationFailureTriggersRedelivery() throws Exception {
        doThrow(new BusinessException(ExceptionType.PLAY_UNAVAILABLE)).when(payments).purchased("fixture");
        mvc.perform(push("expected", PURCHASED).header("Authorization", "Bearer signed"))
                .andExpect(status().isServiceUnavailable());
    }
}
