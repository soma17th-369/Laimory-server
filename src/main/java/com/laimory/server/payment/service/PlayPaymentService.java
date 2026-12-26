package com.laimory.server.payment.service;

import com.laimory.server.common.error.BusinessException;
import com.laimory.server.common.error.ExceptionType;
import com.laimory.server.payment.dto.PlayPurchaseResponse;
import com.laimory.server.payment.google.PlayClient;
import com.laimory.server.payment.google.PlayClient.State;
import com.laimory.server.payment.repository.PlayPurchaseRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RequiredArgsConstructor
public class PlayPaymentService {
    private final PlayClient google;
    private final PlayTokens tokens;
    private final PlayPurchaseTransactions transactions;
    private final PlayPurchaseRepository orders;

    public PlayPurchaseResponse verify(String version, UUID caller, String token) {
        var purchase = google.purchase(token);
        if (purchase.state() == State.PENDING) {
            throw new BusinessException(ExceptionType.PLAY_PENDING);
        }
        byte[] hash = PlayTokens.hash(token);
        if (purchase.state() == State.CANCELLED) {
            transactions.revoke(hash);
            throw new BusinessException(ExceptionType.PLAY_INVALID);
        }
        if (purchase.account() == null || purchase.account().isBlank()) {
            throw new BusinessException(ExceptionType.PLAY_ACCOUNT_MISMATCH);
        }
        var decision = transactions.settle(version, caller, purchase, hash, tokens.encrypt(token, hash));
        if (decision.grant() == null) {
            if (decision.newRejectedPurchaseId() != null && !purchase.test()) {
                refundRejected(decision.newRejectedPurchaseId(), purchase.order(), hash);
            }
            throw new BusinessException(ExceptionType.PLAY_REJECTED);
        }
        if (!decision.grant().alreadyGranted()) {
            try {
                google.consume(purchase.product(), token);
                orders.consumed(hash);
            } catch (RuntimeException failure) {
                // 지급은 이미 커밋되었고 토큰은 재시도 작업이 처리한다.
                log.warn("Play consumption pending after grant");
            }
        }
        return decision.grant();
    }

    private void refundRejected(long purchaseId, String order, byte[] hash) {
        if (order == null) {
            log.error("Rejected Play purchase has no order ID. purchase_id={}", purchaseId);
            return;
        }
        try {
            google.refund(order);
            orders.refundRequested(hash);
        } catch (BusinessException failure) {
            log.error("Play refund request unresolved. purchase_id={}", purchaseId);
        }
    }

    public void purchased(String token) {
        try {
            verify("v1", null, token);
        } catch (BusinessException e) {
            if (e.getExceptionType() == ExceptionType.PLAY_UNAVAILABLE
                    || e.getExceptionType() == ExceptionType.PLAY_PENDING) {
                throw new BusinessException(ExceptionType.PLAY_UNAVAILABLE);
            }
            log.warn("Play notification was not granted: {}", e.getExceptionType());
        }
    }

    public void canceled(String token) {
        var purchase = google.purchase(token);
        if (purchase.state() == State.CANCELLED) {
            transactions.revoke(PlayTokens.hash(token));
        } else {
            // 취소 알림보다 조회 API 상태 반영이 늦으면 다음 전송에서 재확인한다.
            throw new BusinessException(ExceptionType.PLAY_UNAVAILABLE);
        }
    }

    public void retryConsumption() {
        long afterId = 0;
        while (true) {
            var batch = orders.pending(afterId);
            for (var row : batch) {
                afterId = row.id();
                try {
                    String token = tokens.decrypt(row.encryptedToken(), row.hash());
                    var purchase = google.purchase(token);
                    if (purchase.state() == State.CANCELLED) {
                        transactions.revoke(row.hash());
                    } else if (purchase.state() == State.PURCHASED && row.product().equals(purchase.product())) {
                        if (!purchase.consumed()) {
                            google.consume(row.product(), token);
                        }
                        orders.consumed(row.hash());
                    }
                } catch (RuntimeException e) {
                    log.warn("Play consumption retry failed for purchase {}", row.id());
                }
            }
            if (batch.size() < PlayPurchaseRepository.PAGE_SIZE) {
                return;
            }
        }
    }

    public void reconcile() {
        String page = null;
        do {
            var results = google.voided(page);
            for (String token : results.tokens()) {
                transactions.revoke(PlayTokens.hash(token));
            }
            page = results.nextPage();
        } while (page != null && !page.isBlank());
    }
}
