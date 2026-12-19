package com.sharp.controller;

import com.sharp.common.Result;
import com.sharp.service.GmailOAuthService;
import com.sharp.service.GmailOAuthService.ConnectionDetails;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/mail/gmail")
public class GmailOAuthController {
    private final GmailOAuthService gmailOAuthService;

    public GmailOAuthController(GmailOAuthService gmailOAuthService) {
        this.gmailOAuthService = gmailOAuthService;
    }

    @PostMapping("/authorize")
    public ResponseEntity<Result<AuthorizationResponse>> authorize() {
        AuthorizationResponse response = new AuthorizationResponse(gmailOAuthService.authorize());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.ok(response));
    }

    @PostMapping("/complete")
    public ResponseEntity<Result<ConnectionDetails>> complete(@RequestBody CompletionRequest request) {
        ConnectionDetails connection = gmailOAuthService.complete(request.code(), request.state());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.ok(connection));
    }

    @PostMapping("/disconnect")
    public Result<Void> disconnect(@RequestBody DisconnectRequest request) {
        gmailOAuthService.disconnect(request.connectionId());
        return Result.ok();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Void> invalidRequest() {
        return Result.fail("Gmail 授权请求格式不正确");
    }

    public record AuthorizationResponse(String authorizationUrl) {
    }

    public record CompletionRequest(String code, String state) {
    }

    public record DisconnectRequest(String connectionId) {
    }
}
