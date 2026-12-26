package com.laimory.server.payment.google;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

class PlayPushVerifierTest {
    private static final String ISSUER = "https://accounts.google.com";
    private static final String AUDIENCE = "https://example.com/notify";
    private static final String EMAIL = "push@example.com";

    @Test
    void requiresValidSignatureIssuerAudienceExpiryAndVerifiedServiceAccount() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var signer = generator.generateKeyPair();
        var decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) signer.getPublic()).build();
        var verifier = new PlayPushVerifier(decoder, AUDIENCE, EMAIL);

        assertThat(verifier.accepts(signed(signer, claims()))).isTrue();
        assertThat(verifier.accepts(signed(generator.generateKeyPair(), claims()))).isFalse();
        assertThat(verifier.accepts(signed(signer, claims().issuer("https://example.com")))).isFalse();
        assertThat(verifier.accepts(signed(signer, claims().audience("other")))).isFalse();
        assertThat(verifier.accepts(signed(signer, claims().claim("email", "wrong@example.com")))).isFalse();
        assertThat(verifier.accepts(signed(signer, claims().claim("email_verified", false)))).isFalse();
        assertThat(verifier.accepts(signed(signer, claims().expirationTime(new Date(0))))).isFalse();
    }

    private JWTClaimsSet.Builder claims() {
        return new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE).claim("email", EMAIL)
                .claim("email_verified", true).expirationTime(Date.from(Instant.now().plusSeconds(300)));
    }

    private String signed(KeyPair signer, JWTClaimsSet.Builder claims) throws Exception {
        var token = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims.build());
        token.sign(new RSASSASigner(signer.getPrivate()));
        return "Bearer " + token.serialize();
    }
}
