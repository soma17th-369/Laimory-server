package com.laimory.server.payment;

import com.google.auth.oauth2.ServiceAccountCredentials;
import com.laimory.server.payment.google.GooglePlayClient;
import com.laimory.server.payment.google.PlayClient;
import com.laimory.server.payment.google.PlayPushVerifier;
import com.laimory.server.payment.repository.PlayPurchaseRepository;
import com.laimory.server.payment.service.PlayPaymentService;
import com.laimory.server.payment.service.PlayPurchaseTransactions;
import com.laimory.server.payment.service.PlayTokens;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.play.enabled", havingValue = "true")
public class PlayConfiguration {

    @Bean
    PlayClient playClient(@Value("${app.play.package-name}") String packageName,
                          @Value("${app.play.credentials-file}") Path credentialsFile) throws IOException {
        Assert.isTrue(packageName.matches("[A-Za-z0-9_.]+"), "Invalid Play package");
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(5));
        var http = RestClient.builder().requestFactory(factory)
                .baseUrl("https://androidpublisher.googleapis.com/androidpublisher/v3/applications/" + packageName)
                .build();
        try (var input = Files.newInputStream(credentialsFile)) {
            var credentials = ServiceAccountCredentials.fromStream(input)
                    .createScoped("https://www.googleapis.com/auth/androidpublisher");
            return new GooglePlayClient(http, credentials);
        }
    }

    @Bean
    PlayPaymentService playPaymentService(PlayClient client, PlayPurchaseTransactions transactions,
                                          PlayPurchaseRepository orders,
                                          @Value("${app.play.token-key}") String key) {
        return new PlayPaymentService(client, new PlayTokens(key), transactions, orders);
    }

    @Bean
    PlayPushVerifier playPushVerifier(@Value("${app.play.push-audience}") String audience,
                                      @Value("${app.play.push-email}") String email) {
        Assert.hasText(audience, "Play push audience is required");
        Assert.hasText(email, "Play push service account is required");
        var decoder = NimbusJwtDecoder.withJwkSetUri("https://www.googleapis.com/oauth2/v3/certs").build();
        return new PlayPushVerifier(decoder, audience, email);
    }
}
