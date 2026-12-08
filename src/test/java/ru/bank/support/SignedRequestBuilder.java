package ru.bank.support;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.mock.web.MockHttpServletRequest;

public final class SignedRequestBuilder {

    public static final String TIMESTAMP_HEADER = "X-Timestamp";
    public static final String NONCE_HEADER = "X-Nonce";
    public static final String SIGNATURE_HEADER = "X-Signature";

    private static final String DEFAULT_URI = "/api/transfers";
    private static final String DEFAULT_NONCE = "nonce-0123456789ab";
    private static final byte[] DEFAULT_BODY = "{\"amount\":\"100.00\"}".getBytes(StandardCharsets.UTF_8);

    private final Set<String> omittedHeaders = new HashSet<>();
    private String method = "POST";
    private String secret;
    private String signatureOverride;
    private boolean upperCaseSignature;
    private String sentUri = DEFAULT_URI;
    private String signedUri = DEFAULT_URI;
    private byte[] sentBody = DEFAULT_BODY;
    private byte[] signedBody = DEFAULT_BODY;
    private String sentTimestamp;
    private String signedTimestamp;
    private String sentNonce = DEFAULT_NONCE;
    private String signedNonce = DEFAULT_NONCE;

    private SignedRequestBuilder(String secret, Instant now) {
        this.secret = secret;
        this.sentTimestamp = Long.toString(now.getEpochSecond());
        this.signedTimestamp = sentTimestamp;
    }

    public static SignedRequestBuilder signedWith(String secret, Instant now) {
        return new SignedRequestBuilder(secret, now);
    }

    public SignedRequestBuilder method(String method) {
        this.method = method;
        return this;
    }

    public SignedRequestBuilder secret(String secret) {
        this.secret = secret;
        return this;
    }

    public SignedRequestBuilder signature(String signature) {
        this.signatureOverride = signature;
        return this;
    }

    public SignedRequestBuilder upperCaseSignature() {
        this.upperCaseSignature = true;
        return this;
    }

    public SignedRequestBuilder uri(String uri) {
        this.sentUri = uri;
        this.signedUri = uri;
        return this;
    }

    public SignedRequestBuilder sentUri(String uri) {
        this.sentUri = uri;
        return this;
    }

    public SignedRequestBuilder body(byte[] body) {
        this.sentBody = body;
        this.signedBody = body;
        return this;
    }

    public SignedRequestBuilder sentBody(byte[] body) {
        this.sentBody = body;
        return this;
    }

    public SignedRequestBuilder timestamp(String timestamp) {
        this.sentTimestamp = timestamp;
        this.signedTimestamp = timestamp;
        return this;
    }

    public SignedRequestBuilder timestamp(long epochSeconds) {
        return timestamp(Long.toString(epochSeconds));
    }

    public SignedRequestBuilder sentTimestamp(long epochSeconds) {
        this.sentTimestamp = Long.toString(epochSeconds);
        return this;
    }

    public SignedRequestBuilder nonce(String nonce) {
        this.sentNonce = nonce;
        this.signedNonce = nonce;
        return this;
    }

    public SignedRequestBuilder without(String header) {
        omittedHeaders.add(header);
        return this;
    }

    public MockHttpServletRequest build() {
        MockHttpServletRequest request = new MockHttpServletRequest(method, sentUri);
        request.setContent(sentBody);
        addHeader(request, TIMESTAMP_HEADER, sentTimestamp);
        addHeader(request, NONCE_HEADER, sentNonce);
        addHeader(request, SIGNATURE_HEADER, signatureHeaderValue());
        return request;
    }

    private String signatureHeaderValue() {
        if (signatureOverride != null) {
            return signatureOverride;
        }
        String signature = computeSignature();
        return upperCaseSignature ? signature.toUpperCase() : signature;
    }

    private void addHeader(MockHttpServletRequest request, String name, String value) {
        if (!omittedHeaders.contains(name)) {
            request.addHeader(name, value);
        }
    }

    private String computeSignature() {
        String canonical = String.join("\n", signedTimestamp, signedNonce, method, signedUri, sha256Hex(signedBody));
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
