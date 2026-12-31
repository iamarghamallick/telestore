package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.AccountEncryptionService;
import com.argha.telestore.service.EncryptedUploads;
import com.argha.telestore.service.VaultService.Entry;
import org.springframework.web.multipart.MultipartFile;
import java.util.List;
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

    private final EncryptedUploads uploads;

    public AccountEncryptionController(AccountEncryptionService service, EncryptedUploads uploads) {
        this.uploads = uploads;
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

    @GetMapping("/uploads")
    public List<EncryptedUploads.Progress> pending(@AuthenticationPrincipal CustomUserDetails user) {
        return uploads.pending(user.getUserId());
    }

    @PostMapping("/uploads")
    public EncryptedUploads.Progress start(@AuthenticationPrincipal CustomUserDetails user,
            @RequestBody EncryptedUploads.Start request) {
        return uploads.start(user.getUserId(),request);
    }

    @PostMapping("/uploads/{id}/{part:[0-9]+}")
    public void part(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id,
            @PathVariable int part, @RequestParam MultipartFile file) throws java.io.IOException {
        uploads.upload(user.getUserId(),id,part,file);
    }

    @PostMapping("/uploads/{id}/complete")
    public Entry finish(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        return uploads.finish(user.getUserId(),id);
    }

    @DeleteMapping("/uploads/{id}")
    public void cancel(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        uploads.cancel(user.getUserId(),id);
    }

    @GetMapping(value="/files/{id}/thumbnail",produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> thumbnail(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        byte[] bytes=uploads.thumbnail(user.getUserId(),id);
        return bytes==null ? ResponseEntity.noContent().build() : ResponseEntity.ok(bytes);
    }

    @PutMapping(value="/files/{id}/thumbnail",consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveThumbnail(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id,
            jakarta.servlet.http.HttpServletRequest request) throws java.io.IOException {
        byte[] bytes=request.getInputStream().readNBytes(EncryptedUploads.MAX_THUMBNAIL+1);
        uploads.saveThumbnail(user.getUserId(),id,bytes);
    }

    @GetMapping(value="/files/{id}/{part:[0-9]+}",produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] download(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id,
            @PathVariable int part) {
        return uploads.download(user.getUserId(),id,part);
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
