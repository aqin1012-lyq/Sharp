package com.sharp.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharp.dto.MailMessageDto;
import org.junit.jupiter.api.Test;

import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class GmailApiReaderServiceTest {

    private static final String PATH = "/gmail/v1/users/me/messages";

    @Test
    void readsInboxAndSpamAndSortsByGmailInternalDate() {
        List<HttpRequest> requests = new ArrayList<>();
        GmailApiReaderService service = service(request -> {
            requests.add(request);
            assertEquals("Bearer sample-access-token", request.headers().firstValue("Authorization").orElseThrow());
            String path = request.uri().getPath();
            String query = request.uri().getQuery();
            String payload = switch (path) {
                case PATH -> switch (query) {
                    case "maxResults=2&labelIds=INBOX" ->
                            "{\"messages\":[{\"id\":\"older-inbox\"}],\"nextPageToken\":\"page+2\"}";
                    case "maxResults=1&labelIds=INBOX&pageToken=page+2" ->
                            "{\"messages\":[{\"id\":\"last-inbox\"}]}";
                    case "maxResults=2&labelIds=SPAM&includeSpamTrash=true" ->
                            "{\"messages\":[{\"id\":\"new-spam\"}]}";
                    default -> throw new AssertionError(query);
                };
                case PATH + "/older-inbox" -> rawMessage(1700000000000L, "Old inbox", "Hello 2026");
                case PATH + "/last-inbox" -> rawMessage(1699999940000L, "Last inbox", "Older");
                case PATH + "/new-spam" -> rawMessage(1700000060000L, "Your password reset",
                        "Your verification code is 012 345");
                default -> throw new AssertionError(path);
            };
            return response(200, payload);
        });

        List<MailMessageDto> messages = service.fetch("sample-access-token", "all", 2);

        assertEquals(List.of("Your password reset", "Old inbox"),
                messages.stream().map(MailMessageDto::getSubject).toList());
        assertEquals("垃圾箱", messages.get(0).getFolder());
        assertEquals("2023-11-14T22:14:20Z", messages.get(0).getDate());
        assertEquals("012345", messages.get(0).getVerifyCode());
        assertNull(messages.get(1).getVerifyCode());
        assertEquals(6, requests.size());
        assertEquals("maxResults=1&labelIds=INBOX&pageToken=page%2B2", requests.get(2).uri().getRawQuery());
        assertEquals("format=raw&fields=internalDate,raw", requests.get(3).uri().getQuery());
    }

    @Test
    void reportsExpiredAuthorizationWithoutReturningUpstreamBody() {
        GmailApiReaderService service = service(request -> response(401, "{\"error\":\"sensitive-response\"}"));

        GmailConnectionException error = assertThrows(GmailConnectionException.class,
                () -> service.fetch("sample-access-token", "inbox", 10));

        assertTrue(error.getMessage().contains("重新连接"));
        assertFalse(error.getMessage().contains("sensitive-response"));
    }

    @Test
    void reportsUpstreamPermissionErrorInsteadOfEmptySuccess() {
        GmailApiReaderService service = service(request -> response(403, "{\"error\":\"sensitive-response\"}"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.fetch("sample-access-token", "junk", 10));

        assertTrue(error.getMessage().contains("邮件读取授权"));
        assertFalse(error.getMessage().contains("sensitive-response"));
    }

    @Test
    void ignoresMessageDeletedAfterListing() {
        GmailApiReaderService service = service(request -> switch (request.uri().getPath()) {
            case PATH -> response(200, "{\"messages\":[{\"id\":\"deleted\"},{\"id\":\"present\"}]}");
            case PATH + "/deleted" -> response(404, "{\"error\":\"Not found\"}");
            case PATH + "/present" -> response(200, rawMessage(1700000000000L, "Present", "Hello"));
            default -> throw new AssertionError(request.uri());
        });

        assertEquals(List.of("Present"),
                service.fetch("sample-access-token", "inbox", 2).stream().map(MailMessageDto::getSubject).toList());
    }

    private static GmailApiReaderService service(
            Function<HttpRequest, CompletableFuture<GmailApiReaderService.ApiResponse>> transport) {
        return new GmailApiReaderService("https://gmail.example/gmail/v1/", new ObjectMapper(), transport);
    }

    private static CompletableFuture<GmailApiReaderService.ApiResponse> response(int status, String body) {
        return CompletableFuture.completedFuture(new GmailApiReaderService.ApiResponse(status, body));
    }

    private static String rawMessage(long internalDate, String subject, String body) {
        String message = "From: Example <sender@example.test>\r\nSubject: " + subject
                + "\r\nDate: Sat, 1 Jan 2000 00:00:00 +0000\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n" + body;
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(message.getBytes(StandardCharsets.UTF_8));
        return "{\"internalDate\":\"" + internalDate + "\",\"raw\":\"" + raw + "\"}";
    }
}
