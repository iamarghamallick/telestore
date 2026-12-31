package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.DriveConversions;
import com.argha.telestore.service.DriveConversions.*;
import com.argha.telestore.service.VaultChunks;
import com.argha.telestore.service.VaultService.Entry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/account-encryption/conversions")
public class DriveConversionController {
    private final DriveConversions service;
    public DriveConversionController(DriveConversions service) { this.service=service; }

    @ModelAttribute
    public void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL,"private, no-store");
        response.setHeader("X-Content-Type-Options","nosniff");
    }

    @GetMapping
    public State state(@AuthenticationPrincipal CustomUserDetails user) {
        return service.state(user.getUserId());
    }

    @PostMapping
    public void begin(@AuthenticationPrincipal CustomUserDetails user,@RequestBody Begin begin) {
        service.begin(user.getUserId(),begin);
    }

    @PutMapping("/{token}/entry")
    public void prepare(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String token,@RequestBody Entry entry) {
        service.prepare(user.getUserId(),token,entry);
    }

    @GetMapping(value="/{token}/source/{i}",produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] source(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String token,@PathVariable int i) {
        return service.original(user.getUserId(),token,i);
    }

    @PutMapping(value="/{token}/parts/{i}",consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public void stage(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String token,@PathVariable int i,
                      HttpServletRequest request) throws java.io.IOException {
        service.upload(user.getUserId(),token,i,request.getInputStream().readNBytes(VaultChunks.CHUNK+29));
    }

    @GetMapping(value="/{token}/parts/{i}",produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] copy(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String token,@PathVariable int i) {
        return service.copy(user.getUserId(),token,i);
    }

    public record Proof(String digest) {}
    @PostMapping("/{token}/verify/{i}")
    public void verify(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String token,@PathVariable int i,
                       @RequestBody Proof proof) {
        service.verify(user.getUserId(),token,i,proof.digest());
    }

    @PostMapping("/{token}/complete")
    public void complete(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String token,@RequestBody Finish finish) {
        service.finish(user.getUserId(),token,finish);
    }

    @DeleteMapping("/{token}")
    public void cancel(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String token) {
        service.cancel(user.getUserId(),token);
    }

    @DeleteMapping("/cleanup/{id}")
    public boolean cleanup(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String id) {
        return service.retry(user.getUserId(),id);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Void> failure(Exception error) {
        if(error instanceof ResponseStatusException e) return ResponseEntity.status(e.getStatusCode()).build();
        if(error instanceof DuplicateKeyException) return ResponseEntity.status(HttpStatus.CONFLICT).build();
        return ResponseEntity.internalServerError().build();
    }
}
