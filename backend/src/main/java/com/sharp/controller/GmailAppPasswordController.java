package com.sharp.controller;

import com.sharp.common.Result;
import com.sharp.service.GmailAppPasswordService;
import com.sharp.service.GmailAppPasswordService.AccountChoice;
import com.sharp.service.GmailAppPasswordService.ConnectionStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/mail/gmail/accounts")
public class GmailAppPasswordController {
    private final GmailAppPasswordService gmailAppPasswordService;

    public GmailAppPasswordController(GmailAppPasswordService gmailAppPasswordService) {
        this.gmailAppPasswordService = gmailAppPasswordService;
    }

    @GetMapping
    public Result<List<AccountChoice>> accounts(@RequestParam(required = false) String keyword) {
        return Result.ok(gmailAppPasswordService.findAccounts(keyword));
    }

    @GetMapping("/{accountId}/connection")
    public ResponseEntity<Result<ConnectionStatus>> status(@PathVariable long accountId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Result.ok(gmailAppPasswordService.status(accountId)));
    }

    @PostMapping("/{accountId}/connection")
    public ResponseEntity<Result<ConnectionStatus>> bind(@PathVariable long accountId,
                                                         @RequestBody BindRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Result.ok(gmailAppPasswordService.bind(accountId, request.appPassword())));
    }

    @DeleteMapping("/{accountId}/connection")
    public Result<Void> disconnect(@PathVariable long accountId) {
        gmailAppPasswordService.disconnect(accountId);
        return Result.ok();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Void> invalidRequest() {
        return Result.fail("Gmail 绑定请求格式不正确");
    }

    public record BindRequest(String appPassword) {
        @Override
        public String toString() {
            return "BindRequest";
        }
    }
}
