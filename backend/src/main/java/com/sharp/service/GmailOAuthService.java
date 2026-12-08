package com.sharp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharp.common.CurrentUser;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** 浏览器 Google 授权与短期 Gmail 连接。状态和访问令牌仅保存在后端内存。 */
@Service
public class GmailOAuthService {

    private static final String AUTHORIZATION_URL = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final URI TOKEN_URI = URI.create("https://oauth2.googleapis.com/token");
    private static final String SCOPE = "https://www.googleapis.com/auth/gmail.readonly";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(12);
    private static final Duration AUTHORIZATION_TTL = Duration.ofMinutes(10);
    private static final Duration CONNECTION_TTL = Duration.ofHours(1);
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final Pattern BEARER_TOKEN = Pattern.compile("[A-Za-z0-9._~+/-]+=*");

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Clock clock;
    private final String clientId;
    private final String clientSecret;
    private final String redirectUri;
    private final URI profileUri;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentMap<String, PendingAuthorization> pending = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GmailConnection> connections = new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleanup = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "gmail-oauth-cleanup");
        thread.setDaemon(true);
        return thread;
    });

    @Autowired
    public GmailOAuthService(ObjectMapper objectMapper,
                             @Value("${gmail-oauth.client-id:}") String clientId,
                             @Value("${gmail-oauth.client-secret:}") String clientSecret,
                             @Value("${gmail-oauth.redirect-uri:http://localhost:5173/mail-reader}") String redirectUri,
                             @Value("${gmail-oauth.api-base:https://gmail.googleapis.com/gmail/v1}") String apiBase) {
        this(objectMapper, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build(),
                Clock.systemUTC(), clientId, clientSecret, redirectUri, apiBase);
    }

    GmailOAuthService(ObjectMapper objectMapper, HttpClient httpClient, Clock clock, String clientId,
                      String clientSecret, String redirectUri, String apiBase) {
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.clock = clock;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.redirectUri = redirectUri;
        this.profileUri = URI.create(apiBase.replaceAll("/+$", "") + "/users/me/profile");
    }

    public String authorize() {
        String user = currentUser();
        if (clientId.isBlank() || clientSecret.isBlank() || redirectUri.isBlank()) {
            throw new IllegalArgumentException("Gmail 授权未配置，请配置 Google OAuth 客户端和回调地址");
        }
        String state = randomValue();
        String verifier = randomValue();
        String challenge = pkceChallenge(verifier);
        pending.put(state, new PendingAuthorization(user, verifier, clock.instant().plus(AUTHORIZATION_TTL)));
        return AUTHORIZATION_URL + "?client_id=" + encode(clientId)
                + "&redirect_uri=" + encode(redirectUri)
                + "&response_type=code&scope=" + encode(SCOPE)
                + "&access_type=online&prompt=select_account"
                + "&state=" + state + "&code_challenge=" + challenge + "&code_challenge_method=S256";
    }

    public ConnectionDetails complete(String code, String state) {
        String user = currentUser();
        PendingAuthorization authorization = state == null ? null : pending.get(state);
        if (code == null || code.isBlank() || authorization == null || !authorization.owner().equals(user)
                || !authorization.expiresAt().isAfter(clock.instant()) || !pending.remove(state, authorization)) {
            throw new IllegalArgumentException("Gmail 授权请求无效或已过期，请重新授权");
        }

        String form = "grant_type=authorization_code&code=" + encode(code)
                + "&client_id=" + encode(clientId) + "&client_secret=" + encode(clientSecret)
                + "&redirect_uri=" + encode(redirectUri) + "&code_verifier=" + encode(authorization.verifier());
        HttpRequest tokenRequest = HttpRequest.newBuilder(TOKEN_URI).timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        Instant exchangeStarted = clock.instant();
        String exchangeError = "Google 授权码兑换失败，请检查 OAuth 客户端配置后重新授权";
        JsonNode token = sendJson(tokenRequest, exchangeError);
        String accessToken = token.path("access_token").asText("");
        long ttlSeconds = token.path("expires_in").asLong(0);
        if (!BEARER_TOKEN.matcher(accessToken).matches() || ttlSeconds <= 0
                || !"Bearer".equalsIgnoreCase(token.path("token_type").asText())) {
            throw new IllegalArgumentException(exchangeError);
        }
        if (token.hasNonNull("scope") && !SCOPE.equals(token.path("scope").asText().trim())) {
            throw new IllegalArgumentException("Google 返回的 Gmail 权限与只读授权不匹配，请重新授权");
        }

        HttpRequest profileRequest = HttpRequest.newBuilder(profileUri).timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + accessToken).GET().build();
        String profileError = "无法读取 Gmail 账号信息，请确认已启用 Gmail API 并同意只读授权";
        String email = sendJson(profileRequest, profileError).path("emailAddress").asText("");
        if (email.isBlank()) {
            throw new IllegalArgumentException(profileError);
        }

        Instant expiresAt = exchangeStarted.plusSeconds(Math.min(ttlSeconds, CONNECTION_TTL.toSeconds()));
        if (!expiresAt.isAfter(clock.instant())) {
            throw new IllegalArgumentException("Gmail 访问令牌已过期，请重新授权");
        }
        String connectionId = randomValue();
        connections.put(connectionId, new GmailConnection(user, accessToken, expiresAt));
        return new ConnectionDetails(connectionId, email, expiresAt);
    }

    public String requireAccessToken(String connectionId) {
        String user = currentUser();
        GmailConnection connection = connectionId == null ? null : connections.get(connectionId);
        if (connection == null || !connection.owner().equals(user) || !connection.expiresAt().isAfter(clock.instant())) {
            throw new GmailConnectionException("Gmail 连接无效或已过期，请重新授权");
        }
        return connection.accessToken();
    }

    public void disconnect(String connectionId) {
        String user = currentUser();
        if (connectionId != null) {
            connections.computeIfPresent(connectionId, (id, connection) -> connection.owner().equals(user) ? null : connection);
        }
    }

    @PostConstruct
    void startCleanup() {
        cleanup.scheduleWithFixedDelay(this::removeExpired, 1, 1, TimeUnit.MINUTES);
    }

    @PreDestroy
    void close() {
        cleanup.shutdownNow();
        pending.clear();
        connections.clear();
    }

    private void removeExpired() {
        Instant now = clock.instant();
        pending.values().removeIf(authorization -> !authorization.expiresAt().isAfter(now));
        connections.values().removeIf(connection -> !connection.expiresAt().isAfter(now));
    }

    private JsonNode sendJson(HttpRequest request, String failureMessage) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode json = objectMapper.readTree(response.body());
                if (json != null && json.isObject()) {
                    return json;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // 不回传 Google 响应或异常原文，避免在错误提示和日志中暴露凭据。
        }
        throw new IllegalArgumentException(failureMessage);
    }

    private String randomValue() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return BASE64_URL.encodeToString(bytes);
    }

    private static String pkceChallenge(String verifier) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return BASE64_URL.encodeToString(digest.digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法生成 Google 授权凭据", e);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String currentUser() {
        String user = CurrentUser.get();
        if (user == null || user.isBlank()) {
            throw new IllegalArgumentException("请先登录 Sharp");
        }
        return user;
    }

    public record ConnectionDetails(String connectionId, String email, Instant expiresAt) {
    }

    private record PendingAuthorization(String owner, String verifier, Instant expiresAt) {
    }

    private record GmailConnection(String owner, String accessToken, Instant expiresAt) {
    }
}
