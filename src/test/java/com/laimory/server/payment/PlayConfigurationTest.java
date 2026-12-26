package com.laimory.server.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.laimory.server.payment.controller.PlayController;
import com.laimory.server.payment.controller.PlayNotificationController;
import com.laimory.server.payment.google.PlayClient;
import com.laimory.server.payment.repository.PlayPurchaseRepository;
import com.laimory.server.payment.service.CreditStoreService;
import com.laimory.server.payment.service.PlayPurchaseTransactions;
import com.laimory.server.payment.service.PlayRecoveryJobs;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PlayConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PlayConfiguration.class, PlayController.class,
                    PlayNotificationController.class, PlayRecoveryJobs.class)
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(CreditStoreService.class, () -> mock(CreditStoreService.class))
            .withBean(PlayPurchaseRepository.class, () -> mock(PlayPurchaseRepository.class))
            .withBean(PlayPurchaseTransactions.class, () -> mock(PlayPurchaseTransactions.class));

    @Test
    void deploymentWithoutPlayCredentialsDoesNotServeOrProcessPayments() {
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(PlayClient.class)
                .doesNotHaveBean(PlayController.class).doesNotHaveBean(PlayNotificationController.class)
                .doesNotHaveBean(PlayRecoveryJobs.class));
    }

    @Test
    void enabledWiringUsesDedicatedCredentialsWithoutContactingGoogle(@TempDir Path dir) throws Exception {
        var file = dir.resolve("test-account.json");
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var pem = Base64.getMimeEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
        new ObjectMapper().writeValue(file.toFile(), Map.of(
                "type", "service_account", "project_id", "play-test", "private_key_id", "fixture",
                "client_id", "1", "client_email", "test@example.com",
                "private_key", "-----BEGIN PRIVATE KEY-----\n" + pem + "\n-----END PRIVATE KEY-----\n"));
        runner.withPropertyValues("app.play.enabled=true", "app.play.package-name=test.app",
                        "app.play.credentials-file=" + file, "app.play.push-email=push@example.com",
                        "app.play.push-audience=https://example.com", "app.play.push-subscription=test",
                        "app.play.token-key=" + Base64.getEncoder().encodeToString(new byte[32]))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(PlayClient.class)
                        .hasSingleBean(PlayController.class).hasSingleBean(PlayNotificationController.class)
                        .hasSingleBean(PlayRecoveryJobs.class));
    }
}
