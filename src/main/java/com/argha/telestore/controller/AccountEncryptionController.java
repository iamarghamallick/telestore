package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.AccountEncryptionService;
import com.argha.telestore.service.AccountEncryptionService.*;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/account-encryption")
public class AccountEncryptionController {
    private final AccountEncryptionService service;

    public AccountEncryptionController(AccountEncryptionService service) {
        this.service = service;
    }

    @ModelAttribute
    public void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping
    public Settings settings(@AuthenticationPrincipal CustomUserDetails user) {
        return service.settings(user.getUserId());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public void create(@AuthenticationPrincipal CustomUserDetails user, @RequestBody Setup setup) {
        service.create(user.getUserId(), setup);
    }

    @PutMapping("/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void password(@AuthenticationPrincipal CustomUserDetails user, @RequestBody Rewrap change) {
        service.rewrap(user.getUserId(), change);
    }

    // Never forward parser or database exception text containing key material.
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Void> failure(Exception error) {
        if (error instanceof ResponseStatusException e) return ResponseEntity.status(e.getStatusCode()).build();
        if (error instanceof DuplicateKeyException) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        if (error instanceof HttpMessageNotReadableException) return ResponseEntity.badRequest().build();
        return ResponseEntity.internalServerError().build();
    }
}
