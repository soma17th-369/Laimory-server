package com.laimory.server.payment.service;

import com.laimory.server.payment.repository.PlayPurchaseRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.play.enabled", havingValue = "true")
public class PlayRecoveryJobs {
    private final PlayPaymentService payments;
    private final PlayPurchaseRepository orders;
    private final Clock clock;

    @Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT1M")
    public void consume() {
        var pending = orders.backlog();
        if (pending.count() == 0) {
            return;
        }
        long age = Duration.between(pending.oldest(), LocalDateTime.now(clock)).toMinutes();
        if (age >= 60) {
            log.error("Play consumption delayed: count={}, oldestMinutes={}", pending.count(), age);
        } else {
            log.info("Play consumption pending: count={}, oldestMinutes={}", pending.count(), age);
        }
        payments.retryConsumption();
    }

    @Scheduled(cron = "0 0 1 * * *", zone = "Asia/Seoul")
    public void reconcile() {
        try {
            payments.reconcile();
            log.info("Play voided purchases reconciled at {}", clock.instant());
        } catch (RuntimeException e) {
            log.error("Play voided purchases reconciliation failed at {}", clock.instant());
        }
    }
}
