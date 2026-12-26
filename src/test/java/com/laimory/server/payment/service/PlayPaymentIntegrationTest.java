package com.laimory.server.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.laimory.server.common.error.BusinessException;
import com.laimory.server.common.error.ExceptionType;
import com.laimory.server.credit.service.CreditService;
import com.laimory.server.payment.google.PlayClient;
import com.laimory.server.payment.google.PlayClient.Purchase;
import com.laimory.server.payment.google.PlayClient.State;
import com.laimory.server.payment.google.PlayClient.VoidedPage;
import com.laimory.server.payment.repository.PlayPurchaseRepository;
import com.laimory.server.testsupport.SubjectMappingFixtures;
import com.laimory.server.testsupport.TestSubjects;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Tag("integration")
@ActiveProfiles("docker")
class PlayPaymentIntegrationTest {
    private static final UUID OWNER = TestSubjects.id(948_684L);
    private static final String PRODUCT = "test_credit_684";
    private static final String TOKEN = "fixture-purchase-684";
    private static final String ORDER = "fixture-order-684";

    @Autowired JdbcTemplate jdbc;
    @Autowired CreditStoreService stores;
    @Autowired CreditService credits;
    @Autowired PlayPurchaseTransactions transactions;
    @Autowired PlayPurchaseRepository orders;
    @Autowired ObjectMapper mapper;
    private final PlayClient google = mock(PlayClient.class);
    private PlayPaymentService payments;
    private String account;

    @BeforeEach
    void prepare() {
        SubjectMappingFixtures.ensureExists(jdbc, OWNER);
        credits.createDefaultIfAbsent(OWNER);
        jdbc.update("""
                INSERT INTO credit_products (product_id, base_credits, display_order, active, created_at, updated_at)
                VALUES (?,30,0,TRUE,NOW(),NOW())
                """, PRODUCT);
        account = stores.store("v1", OWNER).obfuscatedAccountId();
        payments = new PlayPaymentService(google, new PlayTokens(Base64.getEncoder().encodeToString(new byte[32])),
                transactions, orders);
        when(google.purchase(TOKEN)).thenReturn(purchase(State.PURCHASED, false));
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM google_play_purchases WHERE order_id = ?", ORDER);
        jdbc.update("DELETE FROM credit_products WHERE product_id = ?", PRODUCT);
        SubjectMappingFixtures.deleteSubjectScopedPushRows(jdbc, OWNER);
        jdbc.update("DELETE FROM user_subject_links WHERE subject_id = ?", OWNER.toString());
    }

    private Purchase purchase(State state, boolean consumed) {
        return new Purchase(state, account, PRODUCT, null, null, 1, consumed, true, ORDER, Instant.now());
    }

    private int balance() {
        return credits.getCredit("v1", OWNER).remainingCredits();
    }

    @Test
    void storeIncludesNullablePurchaseOptionUsedForVerification() {
        var item = "/sections/1/data/items/0";
        assertThat(mapper.valueToTree(stores.store("v1", OWNER)).at(item + "/purchaseOptionId").isNull()).isTrue();
        jdbc.update("UPDATE credit_products SET purchase_option_id = 'buy-default' WHERE product_id = ?", PRODUCT);

        var product = mapper.valueToTree(stores.store("v1", OWNER)).at(item);
        assertThat(product.path("purchaseOptionId").asText()).isEqualTo("buy-default");
        assertThat(product.path("offerId").isNull()).isTrue();
        when(google.purchase(TOKEN)).thenReturn(new Purchase(State.PURCHASED, account, PRODUCT,
                product.get("purchaseOptionId").asText(), null, 1, false, true, ORDER, Instant.now()));
        assertThat(payments.verify("v1", OWNER, TOKEN).grantedCredits()).isEqualTo(30);
    }

    @Test
    void storeReturnsStableOpaqueAccountAndOnlyActiveProducts() {
        var response = stores.store("v1", OWNER);
        var json = mapper.valueToTree(response);
        assertThat(response.obfuscatedAccountId()).isEqualTo(account).isNotEqualTo(OWNER.toString());
        assertThat(response.sections()).extracting("type").containsExactly("BALANCE", "PRODUCT_LIST", "NOTICE");
        var items = json.at("/sections/1/data/items");
        assertThat(items.size()).isOne();
        assertThat(items.at("/0/productId").asText()).isEqualTo(PRODUCT);
        assertThat(items.at("/0/event").isNull()).isTrue();
        assertThat(items.at("/0/bonusCredits").intValue()).isZero();
        assertThat(items.at("/0/totalCredits").intValue()).isEqualTo(30);
        jdbc.update("UPDATE credit_products SET active = FALSE WHERE product_id = ?", PRODUCT);
        assertThat(mapper.valueToTree(stores.store("v1", OWNER)).at("/sections/1/data/items").size()).isZero();
        assertThat(payments.verify("v1", OWNER, TOKEN).grantedCredits()).isEqualTo(30);
    }

    @Test
    @Transactional
    void storeReflectsFourProductsInDatabaseOrderWithoutRestart() {
        jdbc.update("UPDATE credit_products SET active = TRUE WHERE product_id IN ('credit_1','credit_7','credit_30')");
        var store = stores.store("v1", OWNER);
        var items = mapper.valueToTree(store).at("/sections/1/data/items");
        assertThat(items.findValuesAsText("productId")).containsExactly(PRODUCT, "credit_1", "credit_7", "credit_30");
    }

    @Test
    void simultaneousAppAndPushGrantOnceAndConsumedReplayReturnsCurrentBalance() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var app = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return payments.verify("v1", OWNER, TOKEN);
            });
            var push = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                payments.purchased(TOKEN);
                return true;
            });
            assertThat(app.get(10, TimeUnit.SECONDS).remainingCredits()).isEqualTo(60);
            assertThat(push.get(10, TimeUnit.SECONDS)).isTrue();
        }
        when(google.purchase(TOKEN)).thenReturn(purchase(State.PURCHASED, true));
        assertThat(payments.verify("v1", OWNER, TOKEN).alreadyGranted()).isTrue();
        assertThat(balance()).isEqualTo(60);
        assertThat(jdbc.queryForObject("SELECT is_test FROM google_play_purchases WHERE order_id = ?",
                Boolean.class, ORDER)).isTrue();
        verify(google).consume(PRODUCT, TOKEN);
    }

    @Test
    void consumptionResponseLossIsRecoveredWithoutChargingOrConsumingTwice() {
        doThrow(new BusinessException(ExceptionType.PLAY_UNAVAILABLE)).when(google).consume(PRODUCT, TOKEN);
        payments.purchased(TOKEN);
        assertThat(orders.pending(0)).hasSize(1);
        assertThat(orders.backlog().count()).isOne();
        when(google.purchase(TOKEN)).thenReturn(purchase(State.PURCHASED, true));
        payments.retryConsumption();
        assertThat(balance()).isEqualTo(60);
        assertThat(orders.pending(0)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT purchase_token_encrypted FROM google_play_purchases WHERE order_id = ?",
                byte[].class, ORDER)).isNull();
        verify(google).consume(PRODUCT, TOKEN);
    }

    @Test
    void retryConsumesOutstandingPurchaseWithoutSecondGrant() {
        doThrow(new BusinessException(ExceptionType.PLAY_UNAVAILABLE)).doNothing().when(google).consume(PRODUCT, TOKEN);
        payments.purchased(TOKEN);
        payments.retryConsumption();
        assertThat(orders.backlog().count()).isZero();
        assertThat(balance()).isEqualTo(60);
        verify(google, times(2)).consume(PRODUCT, TOKEN);
    }

    @Test
    void refundAndDailyPagesDeductOnlyOnceEvenBelowZero() {
        payments.purchased(TOKEN);
        jdbc.update("UPDATE subject_credits SET remaining = 10 WHERE subject_id = ?", OWNER.toString());
        when(google.purchase(TOKEN)).thenReturn(purchase(State.CANCELLED, true));
        payments.canceled(TOKEN);
        assertThat(balance()).isEqualTo(-20);
        when(google.voided(null)).thenReturn(new VoidedPage(List.of("unmatched"), "next"));
        when(google.voided("next")).thenReturn(new VoidedPage(List.of(TOKEN), null));
        payments.reconcile();
        verify(google).voided("next");
        when(google.purchase(TOKEN)).thenReturn(purchase(State.PURCHASED, false));
        payments.purchased(TOKEN);
        assertThat(balance()).isEqualTo(-20);
        when(google.purchase("second")).thenReturn(purchase(State.PURCHASED, false));
        assertThat(payments.verify("v1", OWNER, "second").remainingCredits()).isEqualTo(10);
    }

    @Test
    void dailyReconciliationRecoversMissedNotification() {
        payments.purchased(TOKEN);
        when(google.voided(null)).thenReturn(new VoidedPage(List.of(TOKEN), null));
        payments.reconcile();
        payments.reconcile();
        assertThat(balance()).isEqualTo(30);
    }

    @Test
    void storeRequestAfterWithdrawalCannotReissueAccountDuringErasureGracePeriod() {
        transactions.detach(OWNER, LocalDateTime.of(2026, 12, 26, 9, 0));

        assertThatThrownBy(() -> stores.store("v1", OWNER))
                .isInstanceOf(BusinessException.class).hasMessage("API_AUTHENTICATION_REQUIRED");
        assertThat(jdbc.queryForObject("SELECT google_play_account_id FROM subject_credits WHERE subject_id = ?",
                String.class, OWNER.toString())).isNull();
        payments.purchased(TOKEN);
        assertThat(balance()).isEqualTo(30);
        verify(google, never()).consume(anyString(), anyString());
    }

    @Test
    void withdrawalPreservesDetachedOrderAndLaterRefundDoesNotRecreateBalance() {
        payments.purchased(TOKEN);
        var withdrawal = LocalDateTime.of(2026, 12, 26, 9, 0);
        transactions.detach(OWNER, withdrawal);
        credits.delete(OWNER);
        when(google.purchase(TOKEN)).thenReturn(purchase(State.CANCELLED, true));
        payments.canceled(TOKEN);
        var row = jdbc.queryForMap("SELECT * FROM google_play_purchases WHERE order_id = ?", ORDER);
        assertThat(row.get("subject_id")).isNull();
        assertThat(row.get("account_withdrawn_at")).isEqualTo(withdrawal);
        assertThat(row.get("status")).isEqualTo("REFUNDED");
        assertThat(row.get("revoked_at")).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM subject_credits WHERE subject_id = ?",
                Integer.class, OWNER.toString())).isZero();
    }

    @Test
    void mismatchAndPendingNeverGrantOrRefund() {
        assertThatThrownBy(() -> payments.verify("v1", UUID.randomUUID(), TOKEN))
                .isInstanceOf(BusinessException.class).hasMessage("PLAY_ACCOUNT_MISMATCH");
        when(google.purchase(TOKEN)).thenReturn(purchase(State.PENDING, false));
        assertThatThrownBy(() -> payments.verify("v1", OWNER, TOKEN))
                .isInstanceOf(BusinessException.class).hasMessage("PLAY_PENDING");
        when(google.purchase(TOKEN)).thenReturn(purchase(State.CANCELLED, false));
        payments.canceled(TOKEN);
        assertThat(balance()).isEqualTo(30);
        verify(google, never()).consume(anyString(), anyString());
        verify(google, never()).refund(anyString());
    }

    @Test
    void unknownProductDoesNotCauseAnAutomaticRefund() {
        when(google.purchase(TOKEN)).thenReturn(new Purchase(State.PURCHASED, account, "unknown", null, null,
                1, false, false, ORDER, Instant.now()));
        assertThatThrownBy(() -> payments.verify("v1", OWNER, TOKEN)).hasMessage("PLAY_UNAVAILABLE");
        verify(google, never()).refund(anyString());
        verify(google, never()).consume(anyString(), anyString());
        assertThat(balance()).isEqualTo(30);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @Transactional
    void rejectedPurchaseWithoutOrderIdLogsInternalPurchaseId(CapturedOutput output) {
        when(google.purchase(TOKEN)).thenReturn(new Purchase(State.PURCHASED, account, PRODUCT, null, null,
                2, false, false, null, Instant.now()));

        payments.purchased(TOKEN);

        long id = jdbc.queryForObject("SELECT purchase_id FROM google_play_purchases WHERE product_id = ? AND order_id IS NULL",
                Long.class, PRODUCT);
        assertThat(output.getAll()).contains("purchase_id=" + id).doesNotContain(TOKEN, account);
        verify(google, never()).refund(any());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failedRefundLogsInternalPurchaseIdAndLeavesOrderForManualReview(CapturedOutput output) {
        when(google.purchase(TOKEN)).thenReturn(new Purchase(State.PURCHASED, account, PRODUCT, null, null,
                2, false, false, ORDER, Instant.now()));
        doThrow(new BusinessException(ExceptionType.PLAY_UNAVAILABLE)).when(google).refund(ORDER);

        payments.purchased(TOKEN);
        payments.purchased(TOKEN);

        long id = jdbc.queryForObject("SELECT purchase_id FROM google_play_purchases WHERE order_id = ? AND status = 'REJECTED'",
                Long.class, ORDER);
        assertThat(output.getAll()).contains("purchase_id=" + id).doesNotContain(TOKEN, ORDER, account);
        verify(google).refund(ORDER);
        assertThat(balance()).isEqualTo(30);
    }

    @Test
    void invalidPaidQuantityRequestsRefundOnlyOnceWithoutDebiting() {
        when(google.purchase(TOKEN)).thenReturn(new Purchase(State.PURCHASED, account, PRODUCT, null, null,
                2, false, false, ORDER, Instant.now()));
        assertThatThrownBy(() -> payments.verify("v1", OWNER, TOKEN)).hasMessage("PLAY_REJECTED");
        payments.purchased(TOKEN);
        verify(google).refund(ORDER);
        verify(google, never()).consume(anyString(), anyString());
        assertThat(jdbc.queryForObject("SELECT status FROM google_play_purchases WHERE order_id = ?",
                String.class, ORDER)).isEqualTo("REFUND_REQUESTED");
        when(google.purchase(TOKEN)).thenReturn(purchase(State.CANCELLED, false));
        payments.canceled(TOKEN);
        assertThat(balance()).isEqualTo(30);
    }

    @Test
    void failedBalanceUpdateRollsBackPurchaseAndDoesNotConsume() {
        jdbc.update("UPDATE subject_credits SET remaining = ? WHERE subject_id = ?", Integer.MAX_VALUE, OWNER.toString());
        assertThatThrownBy(() -> payments.verify("v1", OWNER, TOKEN)).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM google_play_purchases WHERE order_id = ?",
                Integer.class, ORDER)).isZero();
        verify(google, never()).consume(anyString(), anyString());
    }
}
