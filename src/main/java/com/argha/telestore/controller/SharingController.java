package com.argha.telestore.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import com.argha.telestore.entity.Sharing;
import com.argha.telestore.entity.Sharing.Role;
import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.SharingService;
import com.argha.telestore.service.SharingService.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

@RestController
@RequestMapping("/api")
public class SharingController {
    private static final String TOKEN = "X-Share-Link";
    private final SharingService sharing;

    public SharingController(SharingService sharing) {
        this.sharing = sharing;
    }

    public record Invite(@NotBlank @Email @Size(max = 254) String email, @NotNull Role role, boolean notifyPeople) {}
    public record LinkRequest(@NotNull Role role) {}
    public record Name(@NotBlank @Size(max = 255) String name) {}

    @GetMapping("/shares/{kind}/{id}")
    public Sharing settings(@AuthenticationPrincipal CustomUserDetails user,
            @PathVariable String kind, @PathVariable String id) {
        return sharing.settings(user.getUserId(), kind, id);
    }

    @PutMapping("/shares/{kind}/{id}/people")
    public GrantResult grant(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String kind,
            @PathVariable String id, @Valid @RequestBody Invite invite) {
        return sharing.grant(user.getUserId(), kind, id, invite.email(), invite.role(), invite.notifyPeople());
    }

    @DeleteMapping("/shares/{kind}/{id}/people/{person}")
    public Sharing revoke(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String kind,
            @PathVariable String id, @PathVariable String person) {
        return sharing.revoke(user.getUserId(), kind, id, person);
    }

    @PutMapping("/shares/{kind}/{id}/link")
    public Sharing link(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String kind,
            @PathVariable String id, @Valid @RequestBody LinkRequest request) {
        return sharing.link(user.getUserId(), kind, id, request.role());
    }

    @DeleteMapping("/shares/{kind}/{id}/link")
    public Sharing restrict(@AuthenticationPrincipal CustomUserDetails user,
            @PathVariable String kind, @PathVariable String id) {
        return sharing.link(user.getUserId(), kind, id, null);
    }

    @GetMapping("/shared")
    public Listing received(@AuthenticationPrincipal CustomUserDetails user) {
        return sharing.received(user.getUserId());
    }

    @GetMapping("/shared/folders/{id}")
    public Listing folder(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        return sharing.browse(user.getUserId(), null, id);
    }

    @GetMapping("/shared/files/{id}/download")
    public ResponseEntity<byte[]> download(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        return attachment(sharing.download(user.getUserId(), null, id));
    }

    @GetMapping("/shared/public")
    public Listing openLink(@RequestHeader(TOKEN) String token, @RequestParam(required = false) String folder) {
        return sharing.browse(null, token, folder);
    }

    @GetMapping("/shared/public/{id}/download")
    public ResponseEntity<byte[]> downloadLink(@RequestHeader(TOKEN) String token, @PathVariable String id) {
        return attachment(sharing.download(null, token, id));
    }

    private ResponseEntity<byte[]> attachment(Download file) {
        String safeName = file.filename().replaceAll("[\\p{Cntrl}]", "_");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(safeName, StandardCharsets.UTF_8).build().toString())
                .body(file.content());
    }

    @PatchMapping("/shared/{kind}/{id}")
    public void rename(@AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value = TOKEN, required = false) String token, @PathVariable String kind,
            @PathVariable String id, @Valid @RequestBody Name request) {
        sharing.rename(user.getUserId(), token, kind, id, request.name());
    }

    @PostMapping("/shared/folder/{id}/children")
    public void create(@AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value = TOKEN, required = false) String token, @PathVariable String id,
            @Valid @RequestBody Name request) {
        sharing.create(user.getUserId(), token, id, request.name());
    }

    @PostMapping("/shared/{kind}/{id}/upload")
    public void upload(@AuthenticationPrincipal CustomUserDetails user,
            @RequestHeader(value = TOKEN, required = false) String token, @PathVariable String kind,
            @PathVariable String id, @RequestParam("file") MultipartFile file) throws IOException {
        sharing.upload(user.getUserId(), token, kind, id, file);
    }
}
