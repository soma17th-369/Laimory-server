package com.laimory.server.payment.service;

import com.laimory.server.common.error.BusinessException;
import com.laimory.server.common.error.ExceptionType;
import com.laimory.server.credit.service.CreditService;
import com.laimory.server.payment.dto.PlayPurchaseResponse;
import com.laimory.server.payment.google.PlayClient.Purchase;
import com.laimory.server.payment.repository.CreditProductRepository;
import com.laimory.server.payment.repository.PlayPurchaseRepository;
import com.laimory.server.payment.repository.PlayPurchaseRepository.Status;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Google 호출은 이 트랜잭션의 앞뒤에서만 실행한다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlayPurchaseTransactions {
    private final CreditService credits;
    private final CreditProductRepository products;
    private final PlayPurchaseRepository orders;

    /** 최종 거절도 커밋해야 하므로 예외 대신 결과를 반환한다. */
    public record Decision(PlayPurchaseResponse grant, Long newRejectedPurchaseId) {}

    @Transactional
    public Decision settle(String version, UUID caller, Purchase purchase, byte[] hash, byte[] encrypted) {
        // 앱과 RTDN이 동시에 들어와도 같은 Play 계정의 지급은 잔액 행에서 직렬화한다.
        UUID owner = credits.lockPlayOwner(purchase.account())
                .orElseThrow(() -> new BusinessException(ExceptionType.PLAY_ACCOUNT_MISMATCH));
        if (caller != null && !owner.equals(caller)) {
            throw new BusinessException(ExceptionType.PLAY_ACCOUNT_MISMATCH);
        }
        var existing = orders.lock(hash);
        if (existing.isPresent()) {
            var row = existing.get();
            if (!owner.equals(row.owner())) {
                throw new BusinessException(ExceptionType.PLAY_ACCOUNT_MISMATCH);
            }
            return switch (row.status()) {
                case GRANTED -> new Decision(new PlayPurchaseResponse(row.product(), row.credits(), 0,
                        row.credits(), credits.getCredit(version, owner).remainingCredits(), true), null);
                case REFUNDED -> throw new BusinessException(ExceptionType.PLAY_INVALID);
                case REJECTED, REFUND_REQUESTED -> new Decision(null, null);
            };
        }
        if (purchase.consumed()) {
            log.error("Consumed Play purchase has no local grant. Check Play order history.");
            throw new BusinessException(ExceptionType.PLAY_INVALID);
        }
        // 카탈로그 누락만으로 다른 상품을 자동 환불하지 않는다. 구성 복구 후 같은 토큰으로 다시 검증한다.
        var product = products.find(purchase.product())
                .orElseThrow(() -> new BusinessException(ExceptionType.PLAY_UNAVAILABLE));
        if (purchase.quantity() != 1 || purchase.offer() != null
                || !Objects.equals(product.purchaseOptionId(), purchase.option())) {
            long id = orders.record(owner, purchase, hash, null, 0);
            return new Decision(null, id);
        }

        int amount = product.baseCredits();
        orders.record(owner, purchase, hash, encrypted, amount);
        int remaining = credits.applyPlayCredits(owner, amount);
        return new Decision(new PlayPurchaseResponse(purchase.product(), amount, 0, amount, remaining, false), null);
    }

    @Transactional
    public void revoke(byte[] hash) {
        orders.lock(hash).ifPresent(row -> {
            boolean deduct = row.status() == Status.GRANTED && row.owner() != null;
            if (orders.refunded(hash, deduct) && deduct) {
                credits.applyPlayCredits(row.owner(), -row.credits());
            }
        });
    }

    @Transactional
    public void detach(UUID owner, LocalDateTime withdrawnAt) {
        credits.closePlayAccount(owner);
        orders.detach(owner, withdrawnAt);
    }
}
