package com.studyroom.support;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds JWTs by hand, including ones this service would never issue: unsigned, signed with
 * another algorithm or key, tampered with, or with claims missing or of the wrong type. Tests use
 * them to prove that the decoder rejects each kind.
 */
public final class TestJwts {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

    private TestJwts() {
    }

    /**
     * The claims of a valid access token for user 42, a student, issued at {@code issuedAt} and
     * valid for an hour. Tests change one claim at a time.
     */
    public static Map<String, Object> validClaims(String issuer, Instant issuedAt) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("sub", "42");
        claims.put("iat", issuedAt.getEpochSecond());
        claims.put("exp", issuedAt.plus(Duration.ofHours(1)).getEpochSecond());
        claims.put("jti", UUID.randomUUID().toString());
        claims.put("role", "STUDENT");
        return claims;
    }

    /** A JOSE header with the given algorithm and {@code typ: JWT}. */
    public static Map<String, Object> header(String algorithm) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", algorithm);
        header.put("typ", "JWT");
        return header;
    }

    /** An HS256 token, like the ones this service issues. */
    public static String hs256(Map<String, Object> claims, byte[] key) {
        return hmac(header("HS256"), claims, key, "HmacSHA256");
    }

    /**
     * A token signed with HMAC. {@code jcaAlgorithm} (HmacSHA256, HmacSHA384 and so on) is applied
     * to the key whatever the header says, so tests can pair any header with any signature.
     */
    public static String hmac(Map<String, Object> header, Map<String, Object> claims, byte[] key, String jcaAlgorithm) {
        String signingInput = encode(header) + "." + encode(claims);
        try {
            Mac mac = Mac.getInstance(jcaAlgorithm);
            mac.init(new SecretKeySpec(key, jcaAlgorithm));
            return signingInput + "." + BASE64URL.encodeToString(mac.doFinal(signingInput.getBytes(US_ASCII)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** An unsigned token: {@code alg: none} and an empty signature. */
    public static String unsigned(Map<String, Object> claims) {
        return encode(header("none")) + "." + encode(claims) + ".";
    }

    /** A token signed with RS256 by a freshly generated RSA key. */
    public static String rs256(Map<String, Object> claims) {
        String signingInput = encode(header("RS256")) + "." + encode(claims);
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(generator.generateKeyPair().getPrivate());
            signature.update(signingInput.getBytes(US_ASCII));
            return signingInput + "." + BASE64URL.encodeToString(signature.sign());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** The token with its payload replaced and its original signature kept: a forgery. */
    public static String withPayload(String token, Map<String, Object> claims) {
        String[] parts = token.split("\\.");
        return parts[0] + "." + encode(claims) + "." + parts[2];
    }

    /** The decoded payload of a compact JWT, without verifying anything. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> payload(String token) {
        byte[] json = Base64.getUrlDecoder().decode(token.split("\\.")[1]);
        return JSON.readValue(json, LinkedHashMap.class);
    }

    private static String encode(Map<String, Object> json) {
        return BASE64URL.encodeToString(JSON.writeValueAsBytes(json));
    }
}
