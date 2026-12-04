package indi.lt.serialtool.service;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;

/** 从签名配置取得公开反馈页地址；所有网络和校验工作在 JavaFX 线程之外执行。 */
public final class FeedbackService {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(10);
    private static final long MAX_VALIDITY_SECONDS = Duration.ofDays(30).toSeconds();
    private static final long MAX_CLOCK_SKEW_SECONDS = Duration.ofMinutes(5).toSeconds();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private FeedbackService() {
    }

    public static CompletableFuture<URI> getFeedbackPage() {
        return CompletableFuture.supplyAsync(() -> {
            Config config = loadConfig();
            byte[] random = new byte[24];
            RANDOM.nextBytes(random);
            String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            URI endpoint = URI.create(config.apiBaseUrl().toString() + "/api/v1/feedback/config");
            String body = "{\"nonce\":\"" + nonce + "\"}";
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .header("Content-Type", "application/json")
                    .timeout(RESPONSE_TIMEOUT)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            return new RequestContext(config, nonce, request);
        }).thenCompose(context -> HTTP_CLIENT.sendAsync(context.request(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(response -> verifyResponse(context, response)));
    }

    private static Config loadConfig() {
        Properties properties = new Properties();
        try (var stream = FeedbackService.class.getResourceAsStream("/feedback.properties")) {
            if (stream == null) {
                throw new FeedbackException("反馈功能未配置");
            }
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new FeedbackException("读取反馈配置失败");
        }
        String apiBase = required(properties, "feedback.apiBaseUrl");
        String appId = required(properties, "feedback.appId");
        String keyId = required(properties, "feedback.keyId");
        String keyBase64 = required(properties, "feedback.publicKeySpkiBase64");
        String allowedUrl = required(properties, "feedback.allowedFeedbackUrl");
        try {
            URI apiBaseUrl = checkedHttpsUri(apiBase);
            if (!isRootPath(apiBaseUrl)) {
                throw new IllegalArgumentException();
            }
            URI allowedFeedbackUrl = checkedHttpsUri(allowedUrl);
            if (!isRootPath(allowedFeedbackUrl)) {
                throw new IllegalArgumentException();
            }
            PublicKey publicKey = KeyFactory.getInstance("Ed25519").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(keyBase64)));
            if (!"EdDSA".equals(publicKey.getAlgorithm()) && !"Ed25519".equals(publicKey.getAlgorithm())) {
                throw new IllegalArgumentException();
            }
            return new Config(URI.create(apiBaseUrl.getScheme() + "://" + apiBaseUrl.getRawAuthority()),
                    appId, keyId, publicKey, allowedFeedbackUrl);
        } catch (Exception ex) {
            throw new FeedbackException("反馈配置无效");
        }
    }

    private static String required(Properties properties, String key) {
        String value = properties.getProperty(key, "").trim();
        if (value.isEmpty()) {
            throw new FeedbackException("反馈功能未配置");
        }
        return value;
    }

    private static URI checkedHttpsUri(String text) {
        URI uri = URI.create(text);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getHost().endsWith(".") || uri.getPort() < -1) {
            throw new IllegalArgumentException();
        }
        return uri;
    }

    private static URI verifyResponse(RequestContext context, HttpResponse<String> response) {
        if (response.statusCode() == 404) {
            throw new FeedbackException("反馈功能暂未启用");
        }
        if (response.statusCode() != 200) {
            throw new FeedbackException("反馈服务暂不可用");
        }
        try {
            JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonObject payload = root.getAsJsonObject("payload");
            Config config = context.config();
            if (!config.keyId().equals(string(root, "keyId"))) {
                throw new IllegalArgumentException();
            }
            long version = integer(payload, "version");
            long issuedAt = integer(payload, "issuedAt");
            long expiresAt = integer(payload, "expiresAt");
            String feedbackUrl = string(payload, "feedbackUrl");
            String nonce = string(payload, "nonce");
            long now = Instant.now().getEpochSecond();
            if (version != 1 || !context.nonce().equals(nonce) || issuedAt <= 0
                    || issuedAt > now + MAX_CLOCK_SKEW_SECONDS || expiresAt <= issuedAt
                    || expiresAt - issuedAt > MAX_VALIDITY_SECONDS || now >= expiresAt) {
                throw new IllegalArgumentException();
            }
            URI signedUrl = checkedHttpsUri(feedbackUrl);
            if (!isRootPath(signedUrl) || !sameAllowedUrl(signedUrl, config.allowedFeedbackUrl())) {
                throw new IllegalArgumentException();
            }
            String canonical = "{\"expiresAt\":" + expiresAt + ",\"feedbackUrl\":" + jsonString(feedbackUrl)
                    + ",\"issuedAt\":" + issuedAt + ",\"nonce\":" + jsonString(nonce)
                    + ",\"version\":" + version + "}";
            String signatureText = string(root, "signature");
            if (!signatureText.matches("[A-Za-z0-9_-]+")) {
                throw new IllegalArgumentException();
            }
            byte[] signatureBytes = Base64.getUrlDecoder().decode(signatureText);
            if (signatureBytes.length != 64 || !Base64.getUrlEncoder().withoutPadding().encodeToString(signatureBytes).equals(signatureText)) {
                throw new IllegalArgumentException();
            }
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(config.publicKey());
            verifier.update(canonical.getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(signatureBytes)) {
                throw new IllegalArgumentException();
            }
            return URI.create(signedUrl.getScheme() + "://" + signedUrl.getRawAuthority() + "/feedback"
                    + "?app_id=" + URLEncoder.encode(config.appId(), StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new FeedbackException("反馈地址校验失败");
        }
    }

    private static boolean sameAllowedUrl(URI signed, URI allowed) {
        return signed.getScheme().equalsIgnoreCase(allowed.getScheme())
                && signed.getHost().equalsIgnoreCase(allowed.getHost())
                && signed.getPort() == allowed.getPort();
    }

    private static boolean isRootPath(URI uri) {
        String path = uri.getRawPath();
        return path == null || path.isEmpty() || "/".equals(path);
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException();
        }
        return value.getAsString();
    }

    private static long integer(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || !value.getAsString().matches("-?(0|[1-9][0-9]*)")) {
            throw new IllegalArgumentException();
        }
        return Long.parseLong(value.getAsString());
    }

    private static String jsonString(String value) {
        StringBuilder result = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\f' -> result.append("\\f");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        result.append(String.format("\\u%04x", (int) ch));
                    } else {
                        result.append(ch);
                    }
                }
            }
        }
        return result.append('"').toString();
    }

    public static String userMessage(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause instanceof java.util.concurrent.CompletionException) {
            cause = cause.getCause();
        }
        return cause instanceof FeedbackException ? cause.getMessage() : "连接反馈服务失败，请稍后重试";
    }

    private record Config(URI apiBaseUrl, String appId, String keyId, PublicKey publicKey, URI allowedFeedbackUrl) {
    }

    private record RequestContext(Config config, String nonce, HttpRequest request) {
    }

    private static final class FeedbackException extends RuntimeException {
        private FeedbackException(String message) {
            super(message);
        }
    }
}
