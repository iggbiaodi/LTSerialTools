package indi.lt.serialtool.service;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import indi.lt.serialtool.view.BaseStage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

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
    private static final Logger LOG = LogManager.getLogger(FeedbackService.class);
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
            LOG.debug("开始获取反馈页面，读取本地反馈配置");
            Config config = loadConfig();
            byte[] random = new byte[24];
            RANDOM.nextBytes(random);
            String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            String apiBase = config.apiBaseUrl().toString().replaceAll("/+$", "");
            URI endpoint = URI.create(apiBase + "/api/v1/feedback/config");
            String body = "{\"nonce\":\"" + nonce + "\"}";
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .header("Content-Type", "application/json")
                    .timeout(RESPONSE_TIMEOUT)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            LOG.debug("请求反馈配置接口：method=POST, endpoint={}", endpoint);
            return new RequestContext(config, nonce, request);
        }).thenCompose(context -> HTTP_CLIENT.sendAsync(context.request(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(response -> verifyResponse(context, response)))
                .whenComplete((page, failure) -> {
                    if (failure != null) {
                        LOG.debug("获取反馈页面失败", failure);
                    } else {
                        LOG.debug("反馈页面链接已生成：{}", page);
                    }
                });
    }

    private static Config loadConfig() {
        Properties properties = new Properties();
        try (var stream = FeedbackService.class.getResourceAsStream("/feedback.properties")) {
            if (stream == null) {
                LOG.debug("未找到本地反馈配置文件 /feedback.properties");
                throw new FeedbackException("反馈功能未配置");
            }
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            LOG.debug("读取本地反馈配置文件失败", ex);
            throw new FeedbackException("读取反馈配置失败");
        }
        String apiBase = required(properties, "feedback.apiBaseUrl");
        String appId = properties.getProperty("feedback.appId", "").trim();
        String keyBase64 = required(properties, "feedback.publicKeySpkiBase64");
        try {
            URI apiBaseUrl = checkedWebUri(apiBase);
            if (apiBaseUrl.getRawQuery() != null || apiBaseUrl.getRawFragment() != null) {
                throw new IllegalArgumentException();
            }
            PublicKey publicKey = KeyFactory.getInstance("Ed25519").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(keyBase64)));
            if (!"EdDSA".equals(publicKey.getAlgorithm()) && !"Ed25519".equals(publicKey.getAlgorithm())) {
                throw new IllegalArgumentException();
            }
            LOG.debug("反馈配置加载成功：apiBaseUrl={}, appId={}, 公钥算法={}",
                    apiBaseUrl, appId, publicKey.getAlgorithm());
            return new Config(apiBaseUrl, appId, publicKey);
        } catch (Exception ex) {
            LOG.debug("反馈配置解析或公钥加载失败", ex);
            throw new FeedbackException("反馈配置无效");
        }
    }

    private static String required(Properties properties, String key) {
        String value = properties.getProperty(key, "").trim();
        if (value.isEmpty()) {
            LOG.debug("反馈配置缺少必填项：{}", key);
            throw new FeedbackException("反馈功能未配置");
        }
        return value;
    }

    private static URI checkedWebUri(String text) {
        URI uri = URI.create(text);
        if ((!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getPort() < -1) {
            throw new IllegalArgumentException();
        }
        return uri;
    }

    private static URI verifyResponse(RequestContext context, HttpResponse<String> response) {
        LOG.debug("收到反馈配置响应：endpoint={}, status={}", context.request().uri(), response.statusCode());
        if (response.statusCode() == 404) {
            LOG.debug("反馈配置接口返回 404，反馈功能暂未启用");
            throw new FeedbackException("反馈功能暂未启用");
        }
        if (response.statusCode() != 200) {
            LOG.debug("反馈配置接口返回非成功状态，停止认证：status={}", response.statusCode());
            throw new FeedbackException("反馈服务暂不可用");
        }
        String stage = "解析响应字段";
        try {
            JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonObject payload = root.getAsJsonObject("payload");
            Config config = context.config();
            long version = integer(payload, "version");
            long issuedAt = integer(payload, "issuedAt");
            long expiresAt = integer(payload, "expiresAt");
            String feedbackUrl = string(payload, "feedbackUrl");
            String nonce = string(payload, "nonce");
            long now = Instant.now().getEpochSecond();
            stage = "校验协议版本、随机数和有效期";
            LOG.debug("校验反馈响应：version={}, nonceMatched={}, issuedAt={}, expiresAt={}, now={}",
                    version, context.nonce().equals(nonce), issuedAt, expiresAt, now);
            if (version != 1 || !context.nonce().equals(nonce) || issuedAt <= 0
                    || issuedAt > now + MAX_CLOCK_SKEW_SECONDS || expiresAt <= issuedAt
                    || expiresAt - issuedAt > MAX_VALIDITY_SECONDS || now >= expiresAt) {
                throw new IllegalArgumentException();
            }
            LOG.debug("反馈响应协议版本、随机数和有效期校验通过");
            stage = "校验反馈地址格式";
            URI signedUrl = checkedWebUri(feedbackUrl);
            String canonical = "{\"expiresAt\":" + expiresAt + ",\"feedbackUrl\":" + jsonString(feedbackUrl)
                    + ",\"issuedAt\":" + issuedAt + ",\"nonce\":" + jsonString(nonce)
                    + ",\"version\":" + version + "}";
            stage = "解析签名编码";
            String signatureText = string(root, "signature");
            if (!signatureText.matches("[A-Za-z0-9_-]+")) {
                throw new IllegalArgumentException();
            }
            byte[] signatureBytes = Base64.getUrlDecoder().decode(signatureText);
            if (signatureBytes.length != 64 || !Base64.getUrlEncoder().withoutPadding().encodeToString(signatureBytes).equals(signatureText)) {
                throw new IllegalArgumentException();
            }
            stage = "使用本地公钥验证服务端签名";
            LOG.debug("开始使用本地 Ed25519 公钥验证服务端签名");
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(config.publicKey());
            verifier.update(canonical.getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(signatureBytes)) {
                throw new IllegalArgumentException();
            }
            LOG.debug("服务端签名验证通过");
            stage = "生成反馈页面链接";
            return feedbackPage(signedUrl, config.appId());
        } catch (Exception ex) {
            LOG.debug("反馈响应处理失败，阶段：{}", stage, ex);
            throw new FeedbackException("反馈地址校验失败");
        }
    }

    private static URI feedbackPage(URI signedUrl, String appId) {
        String path = isRootPath(signedUrl) ? "/feedback" : signedUrl.getRawPath();
        String query = signedUrl.getRawQuery();
        boolean hasAppId = query != null && java.util.Arrays.stream(query.split("&"))
                .anyMatch(part -> "app_id".equals(java.net.URLDecoder.decode(
                        part.split("=", 2)[0], StandardCharsets.UTF_8)));
        if (!appId.isEmpty() && !hasAppId) {
            query = (query == null || query.isEmpty() ? "" : query + "&")
                    + "app_id=" + URLEncoder.encode(appId, StandardCharsets.UTF_8);
        }
        // 使用客户端当前版本，替换服务端地址中可能存在的旧版本参数。
        String existingQuery = query == null ? "" : java.util.Arrays.stream(query.split("&"))
                .filter(part -> !"app_version".equals(java.net.URLDecoder.decode(
                        part.split("=", 2)[0], StandardCharsets.UTF_8)))
                .collect(java.util.stream.Collectors.joining("&"));
        query = (existingQuery.isEmpty() ? "" : existingQuery + "&")
                + "app_version=" + URLEncoder.encode(BaseStage.APP_VERSION, StandardCharsets.UTF_8);
        return URI.create(signedUrl.getScheme() + "://" + signedUrl.getRawAuthority() + path
                + (query == null ? "" : "?" + query)
                + (signedUrl.getRawFragment() == null ? "" : "#" + signedUrl.getRawFragment()));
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

    private record Config(URI apiBaseUrl, String appId, PublicKey publicKey) {
    }

    private record RequestContext(Config config, String nonce, HttpRequest request) {
    }

    private static final class FeedbackException extends RuntimeException {
        private FeedbackException(String message) {
            super(message);
        }
    }
}
