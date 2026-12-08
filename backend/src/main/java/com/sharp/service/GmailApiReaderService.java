package com.sharp.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharp.dto.MailMessageDto;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** 使用已授权账号的访问令牌，通过 Gmail API 只读取件。 */
@Service
public class GmailApiReaderService {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(45);
    private static final int MAX_CONCURRENT_READS = 6;
    private static final String MESSAGES_PATH = "/users/me/messages";

    private final String apiBase;
    private final ObjectMapper objectMapper;
    private final Function<HttpRequest, CompletableFuture<ApiResponse>> sendRequest;

    @Autowired
    public GmailApiReaderService(
            @Value("${gmail-oauth.api-base:https://gmail.googleapis.com/gmail/v1}") String apiBase,
            ObjectMapper objectMapper) {
        this(apiBase, objectMapper, gmailTransport());
    }

    GmailApiReaderService(String apiBase, ObjectMapper objectMapper,
                          Function<HttpRequest, CompletableFuture<ApiResponse>> sendRequest) {
        this.apiBase = apiBase.replaceFirst("/+$", "");
        this.objectMapper = objectMapper;
        this.sendRequest = sendRequest;
    }

    public List<MailMessageDto> fetch(String accessToken, String folder, int limit) {
        long deadline = System.nanoTime() + FETCH_TIMEOUT.toNanos();
        int maxResults = Math.min(Math.max(limit, 1), 30);
        String selection = MailTextUtil.isBlank(folder) ? "all" : folder.trim().toLowerCase(Locale.ROOT);
        List<Mailbox> mailboxes = switch (selection) {
            case "inbox" -> List.of(Mailbox.INBOX);
            case "junk" -> List.of(Mailbox.SPAM);
            case "all" -> List.of(Mailbox.INBOX, Mailbox.SPAM);
            default -> throw new IllegalArgumentException("Gmail 邮件文件夹只支持收件箱和垃圾邮件");
        };
        Map<String, Mailbox> uniqueMessages = new LinkedHashMap<>();
        Map<Mailbox, CompletableFuture<JsonNode>> firstPages = new LinkedHashMap<>();
        try {
            for (Mailbox mailbox : mailboxes) {
                firstPages.put(mailbox, loadMessagePage(accessToken, mailbox, maxResults, "", deadline));
            }
            firstPages.forEach((mailbox, firstPage) -> {
                for (String id : listMessageIds(accessToken, mailbox, maxResults, firstPage, deadline)) {
                    uniqueMessages.put(id, mailbox);
                }
            });
        } finally {
            firstPages.values().forEach(request -> request.cancel(true));
        }

        List<FetchedMessage> messages = new ArrayList<>();
        List<CompletableFuture<FetchedMessage>> batch = new ArrayList<>(MAX_CONCURRENT_READS);
        try {
            uniqueMessages.forEach((id, mailbox) -> {
                batch.add(readMessage(accessToken, id, mailbox, deadline));
                if (batch.size() == MAX_CONCURRENT_READS) {
                    collectMessages(batch, messages);
                }
            });
            collectMessages(batch, messages);
        } finally {
            batch.forEach(request -> request.cancel(true));
        }
        return messages.stream()
                .sorted(Comparator.comparingLong(FetchedMessage::receivedAt).reversed())
                .limit(maxResults)
                .map(FetchedMessage::message)
                .toList();
    }

    private Set<String> listMessageIds(String accessToken, Mailbox mailbox, int limit,
                                       CompletableFuture<JsonNode> firstPage, long deadline) {
        Set<String> ids = new LinkedHashSet<>();
        Set<String> seenPageTokens = new HashSet<>();
        JsonNode page = complete(firstPage);
        while (true) {
            JsonNode records = page.path("messages");
            if (!records.isMissingNode() && !records.isArray()) {
                throw new IllegalArgumentException("Gmail 返回的邮件列表格式异常");
            }
            for (JsonNode record : records) {
                String id = record.path("id").asText("");
                if (id.isBlank()) {
                    throw new IllegalArgumentException("Gmail 返回的邮件缺少标识");
                }
                ids.add(id);
                if (ids.size() >= limit) {
                    return ids;
                }
            }
            String pageToken = page.path("nextPageToken").asText("");
            if (pageToken.isEmpty()) {
                return ids;
            }
            if (!seenPageTokens.add(pageToken)) {
                throw new IllegalArgumentException("Gmail 返回的邮件分页标识重复");
            }
            page = complete(loadMessagePage(accessToken, mailbox, limit - ids.size(), pageToken, deadline));
        }
    }

    private CompletableFuture<JsonNode> loadMessagePage(String accessToken, Mailbox mailbox, int limit,
                                                        String pageToken, long deadline) {
        String query = "?maxResults=" + limit + "&labelIds=" + mailbox.name()
                + (mailbox == Mailbox.SPAM ? "&includeSpamTrash=true" : "")
                + (pageToken.isEmpty() ? "" : "&pageToken=" + encode(pageToken));
        return getJson(accessToken, MESSAGES_PATH + query, deadline, false);
    }

    private CompletableFuture<FetchedMessage> readMessage(String accessToken, String id, Mailbox mailbox, long deadline) {
        // RAW includes attachments. Read a bounded batch and only return the displayed text/HTML.
        String path = MESSAGES_PATH + "/" + encode(id) + "?format=raw&fields=internalDate,raw";
        return getJson(accessToken, path, deadline, true).thenApply(data -> {
            if (data == null) {
                return null;
            }
            long receivedAt = data.path("internalDate").asLong(-1);
            String raw = data.path("raw").asText("");
            if (receivedAt < 0 || raw.isBlank()) {
                throw new IllegalArgumentException("Gmail 返回的邮件缺少接收时间或正文");
            }
            MailMessageDto message = GmailMessageParser.parse(raw, mailbox.displayName, Instant.ofEpochMilli(receivedAt));
            return new FetchedMessage(receivedAt, message);
        });
    }

    private CompletableFuture<JsonNode> getJson(String accessToken, String path, long deadline, boolean allowMissing) {
        long timeout = Math.min(REQUEST_TIMEOUT.toNanos(), deadline - System.nanoTime());
        if (timeout <= 0) {
            throw new IllegalArgumentException("Gmail 取件超时，请稍后重试");
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(apiBase + path))
                .timeout(Duration.ofNanos(timeout))
                .header("Authorization", "Bearer " + accessToken)
                .header("Accept", "application/json")
                .GET()
                .build();
        return sendRequest.apply(request).orTimeout(timeout, TimeUnit.NANOSECONDS).thenApply(response -> {
            if (response.statusCode() == 404 && allowMissing) {
                // An email can be deleted between listing it and loading its content.
                return null;
            }
            switch (response.statusCode()) {
                case 200 -> { }
                case 401 -> throw new GmailConnectionException("Gmail 授权已失效，请重新连接 Google 账号");
                case 403 -> throw new IllegalArgumentException("Gmail 拒绝读取邮件，请检查 Gmail API 和账号的邮件读取授权");
                case 429 -> throw new IllegalArgumentException("Gmail 请求过于频繁，请稍后再试");
                default -> throw new IllegalArgumentException("Gmail 取件失败，服务返回 HTTP " + response.statusCode());
            }
            try {
                JsonNode json = objectMapper.readTree(response.body());
                if (json != null && json.isObject()) {
                    return json;
                }
            } catch (JsonProcessingException ignored) {
                // 上游响应中可能包含敏感数据，只返回固定提示。
            }
            throw new IllegalArgumentException("Gmail 返回的邮件数据格式异常");
        });
    }

    private static void collectMessages(List<CompletableFuture<FetchedMessage>> batch, List<FetchedMessage> messages) {
        for (CompletableFuture<FetchedMessage> message : batch) {
            FetchedMessage fetched = complete(message);
            if (fetched != null) {
                messages.add(fetched);
            }
        }
        batch.clear();
    }

    private static <T> T complete(CompletableFuture<T> request) {
        try {
            return request.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof GmailConnectionException connection) {
                throw connection;
            }
            if (e.getCause() instanceof IllegalArgumentException upstream) {
                throw upstream;
            }
            throw new IllegalArgumentException("连接 Gmail API 失败，请稍后重试");
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static Function<HttpRequest, CompletableFuture<ApiResponse>> gmailTransport() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return request -> client.sendAsync(request, info -> info.statusCode() == 200
                        ? HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
                        : HttpResponse.BodySubscribers.replacing(""))
                .thenApply(response -> new ApiResponse(response.statusCode(), response.body()));
    }

    private enum Mailbox {
        INBOX("收件箱"),
        SPAM("垃圾箱");

        private final String displayName;

        Mailbox(String displayName) {
            this.displayName = displayName;
        }
    }

    private record FetchedMessage(long receivedAt, MailMessageDto message) { }

    record ApiResponse(int statusCode, String body) { }
}
