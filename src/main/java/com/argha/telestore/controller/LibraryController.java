package com.argha.telestore.controller;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.LibraryService;
import com.argha.telestore.service.SharingService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/api/library")
public class LibraryController {
    private static final String ITEM = "(file|folder):[a-zA-Z0-9_-]{1,128}";
    public record Star(@NotNull Boolean starred) {}
    public record Legacy(@NotBlank String userId,
            @NotNull @Size(max = 500) List<@NotNull @Pattern(regexp = ITEM) String> stars,
            @NotNull @Size(max = 60) List<@NotNull @Pattern(regexp = ITEM) String> recent) {}

    private final LibraryService library;
    private final SharingService sharing;

    public LibraryController(LibraryService library, SharingService sharing) {
        this.library = library;
        this.sharing = sharing;
    }

    @GetMapping("/{section}/shared")
    public SharingService.Listing shared(@AuthenticationPrincipal CustomUserDetails user,
            @PathVariable String section) {
        return sharing.saved(user.getUserId(), section);
    }

    @PutMapping("/shared/{kind}/{id}/star")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void starShared(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String kind,
            @PathVariable String id, @Valid @RequestBody Star change) {
        sharing.star(user.getUserId(), kind, id, change.starred());
    }

    @PostMapping("/shared/{kind}/{id}/open")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void openShared(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String kind,
            @PathVariable String id) {
        sharing.opened(user.getUserId(), kind, id);
    }

    @GetMapping("/{section}/folders")
    public List<Folder> folders(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String section) {
        return library.folders(user.getUserId(), section);
    }

    @PutMapping("/{kind}/{id}/star")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void star(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String kind,
            @PathVariable String id, @Valid @RequestBody Star change) {
        library.star(user.getUserId(), kind, id, change.starred());
    }

    @PostMapping("/{kind}/{id}/open")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void open(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String kind,
            @PathVariable String id) {
        library.opened(user.getUserId(), kind, id);
    }

    @PostMapping("/import")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void importLegacy(@AuthenticationPrincipal CustomUserDetails user, @Valid @RequestBody Legacy data) {
        library.importLegacy(user.getUserId(), data.userId(), data.stars(), data.recent());
    }
}
