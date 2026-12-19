package com.sharp.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharp.common.CurrentUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class GmailOAuthServiceTest {
    private static final Instant NOW = Instant.parse("2026-01-02T03:04:05Z");
    private static final String REDIRECT = "http://localhost:5173/mail-reader";
    private static final String SCOPE = "https://www.googleapis.com/auth/gmail.readonly";
    private final Clock clock = mock(Clock.class, withSettings().mockMaker(MockMakers.SUBCLASS));
    private final HttpClient httpClient = mock(HttpClient.class, withSettings().mockMaker(MockMakers.SUBCLASS));
    private final GmailOAuthService oauth = new GmailOAuthService(new ObjectMapper(), httpClient, clock,
            "fake-client-id", "fake-client-secret", REDIRECT, "https://gmail.test/gmail/v1/");

    @AfterEach
    void clearUser() {
        CurrentUser.clear();
        oauth.close();
    }

    @Test
    void createsReadOnlyAuthorizationAndRejectsCrossUserAndExpiredCallbacks() {
        when(clock.instant()).thenReturn(NOW);
        CurrentUser.set("alice");
        String authorizationUrl = oauth.authorize();
        var params = Arrays.stream(URI.create(authorizationUrl).getRawQuery().split("&"))
                .map(param -> param.split("=", 2))
                .collect(Collectors.toMap(param -> param[0], param -> URLDecoder.decode(param[1], StandardCharsets.UTF_8)));
        assertEquals(SCOPE, params.get("scope"));
        assertEquals(REDIRECT, params.get("redirect_uri"));
        assertEquals("online", params.get("access_type"));
        assertEquals("S256", params.get("code_challenge_method"));
        assertTrue(params.get("code_challenge").matches("[A-Za-z0-9_-]{43}"));
        assertTrue(params.get("state").matches("[A-Za-z0-9_-]{43}"));
        assertFalse(authorizationUrl.contains("fake-client-secret"));

        CurrentUser.set("bob");
        assertThrows(IllegalArgumentException.class, () -> oauth.complete("fake-code", params.get("state")));
        CurrentUser.set("alice");
        when(clock.instant()).thenReturn(NOW.plusSeconds(600));
        assertThrows(IllegalArgumentException.class, () -> oauth.complete("fake-code", params.get("state")));
        verifyNoInteractions(httpClient);
    }

    @Test
    void consumesStateAndRestrictsConnectionAccessAndDisconnectToOwner() throws Exception {
        stubGoogle();
        when(clock.instant()).thenReturn(NOW);
        CurrentUser.set("alice");
        String state = stateFrom(oauth.authorize());

        CurrentUser.set("bob");
        assertThrows(IllegalArgumentException.class, () -> oauth.complete("fake-code", state));

        CurrentUser.set("alice");
        var connection = oauth.complete("fake-code", state);
        assertEquals("alice@example.com", connection.email());
        assertEquals(NOW.plusSeconds(3600), connection.expiresAt());
        assertEquals("fake-bearer", oauth.requireAccessToken(connection.connectionId()));
        assertThrows(IllegalArgumentException.class, () -> oauth.complete("fake-code", state));

        CurrentUser.set("bob");
        assertThrows(GmailConnectionException.class, () -> oauth.requireAccessToken(connection.connectionId()));
        oauth.disconnect(connection.connectionId());

        CurrentUser.set("alice");
        assertEquals("fake-bearer", oauth.requireAccessToken(connection.connectionId()));
        oauth.disconnect(connection.connectionId());
        assertThrows(GmailConnectionException.class, () -> oauth.requireAccessToken(connection.connectionId()));

        var expiringConnection = oauth.complete("another-fake-code", stateFrom(oauth.authorize()));
        when(clock.instant()).thenReturn(expiringConnection.expiresAt());
        assertThrows(GmailConnectionException.class, () -> oauth.requireAccessToken(expiringConnection.connectionId()));
    }

    private void stubGoogle() throws Exception {
        when(httpClient.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(invocation -> {
                    HttpRequest request = invocation.getArgument(0);
                    @SuppressWarnings("unchecked")
                    HttpResponse<String> response = mock(HttpResponse.class, withSettings().mockMaker(MockMakers.SUBCLASS));
                    when(response.statusCode()).thenReturn(200);
                    if (request.uri().equals(URI.create("https://oauth2.googleapis.com/token"))) {
                        assertEquals("POST", request.method());
                        when(response.body()).thenReturn("""
                                {
                                  "access_token": "fake-bearer",
                                  "token_type": "Bearer",
                                  "expires_in": 7200,
                                  "scope": "https://www.googleapis.com/auth/gmail.readonly"
                                }
                                """);
                    } else {
                        assertEquals(URI.create("https://gmail.test/gmail/v1/users/me/profile"), request.uri());
                        assertEquals("Bearer fake-bearer", request.headers().firstValue("Authorization").orElseThrow());
                        when(response.body()).thenReturn("{\"emailAddress\":\"alice@example.com\"}");
                    }
                    return response;
                });
    }

    private static String stateFrom(String authorizationUrl) {
        return Arrays.stream(URI.create(authorizationUrl).getRawQuery().split("&"))
                .filter(param -> param.startsWith("state="))
                .map(param -> param.substring("state=".length()))
                .findFirst().orElseThrow();
    }
}
