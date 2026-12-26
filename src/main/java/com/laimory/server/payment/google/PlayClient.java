package com.laimory.server.payment.google;

import java.time.Instant;
import java.util.List;

public interface PlayClient {
    Purchase purchase(String token);
    void consume(String productId, String token);
    void refund(String orderId);
    VoidedPage voided(String pageToken);

    enum State { PURCHASED, PENDING, CANCELLED }

    record Purchase(State state, String account, String product, String option, String offer, int quantity,
                    boolean consumed, boolean test, String order, Instant completedAt) {
        @Override
        public String toString() {
            return "Purchase[" + state + "]";
        }
    }

    record VoidedPage(List<String> tokens, String nextPage) {
        @Override
        public String toString() {
            return "VoidedPage[count=" + tokens.size() + "]";
        }
    }
}
