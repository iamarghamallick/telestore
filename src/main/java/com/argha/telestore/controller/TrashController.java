package com.argha.telestore.controller;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import com.argha.telestore.entity.TrashEntry;
import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.TrashService;

@RestController
@RequestMapping("/api/trash")
public class TrashController {
    private final TrashService trash;

    public TrashController(TrashService trash) {
        this.trash = trash;
    }

    @GetMapping
    public List<TrashEntry> list(@AuthenticationPrincipal CustomUserDetails user) {
        return trash.list(user.getUserId());
    }

    @PostMapping("/{id}/restore")
    public TrashService.Restored restore(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        return trash.restore(user.getUserId(), id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteForever(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        trash.deleteForever(user.getUserId(), id);
    }
}
