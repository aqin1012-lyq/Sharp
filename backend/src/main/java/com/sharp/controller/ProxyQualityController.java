package com.sharp.controller;

import com.sharp.common.CurrentUser;
import com.sharp.common.Result;
import com.sharp.service.ProxyQualityService;
import com.sharp.service.ProxyQualityService.CheckRequest;
import com.sharp.service.ProxyQualityService.CheckResult;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/proxy-quality")
public class ProxyQualityController {

    private final ProxyQualityService service;

    public ProxyQualityController(ProxyQualityService service) {
        this.service = service;
    }

    @PostMapping("/check")
    public ResponseEntity<Result<CheckResult>> check(@RequestBody CheckRequest request) {
        return response(Result.ok(service.check(request, CurrentUser.get())));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Result<CheckResult>> handleCheckFailure(IllegalArgumentException ex) {
        return response(Result.fail(ex.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Result<CheckResult>> handleInvalidRequest() {
        return response(Result.fail("检测参数格式不正确"));
    }

    private ResponseEntity<Result<CheckResult>> response(Result<CheckResult> result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
