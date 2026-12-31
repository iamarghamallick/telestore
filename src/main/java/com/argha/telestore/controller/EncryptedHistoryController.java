package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.EncryptedHistory;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/account-encryption/history")
public class EncryptedHistoryController {
    private final EncryptedHistory history;
    public EncryptedHistoryController(EncryptedHistory history){this.history=history;}

    @ModelAttribute
    public void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL,"private, no-store");
        response.setHeader("X-Content-Type-Options","nosniff");
    }

    @GetMapping("/{kind:files|folders}/{id}")
    public EncryptedHistory.History list(@AuthenticationPrincipal CustomUserDetails user,
                                        @PathVariable String kind,@PathVariable String id) {
        return history.list(user.getUserId(),id,kind.equals("folders"));
    }

    @GetMapping(value="/files/{id}/{version}/{part}",produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] part(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String id,
                       @PathVariable String version,@PathVariable int part) {
        return history.part(user.getUserId(),id,version,part);
    }

    public record Restore(String expectedMetadata) {}
    @PostMapping("/files/{id}/{version}/restore")
    public void restore(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String id,
                        @PathVariable String version,@RequestBody Restore request) {
        history.restore(user.getUserId(),id,version,request.expectedMetadata());
    }
}
