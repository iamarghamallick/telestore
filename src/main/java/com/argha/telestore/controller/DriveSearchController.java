package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.DriveSearch;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
public class DriveSearchController {
    private final DriveSearch search;
    public DriveSearchController(DriveSearch search){this.search=search;}

    @PostMapping("/api/drive/search")
    public ResponseEntity<DriveSearch.Page> search(@AuthenticationPrincipal CustomUserDetails user,
                                                   @RequestBody DriveSearch.Filter filter) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(search.search(user.getUserId(),filter));
    }
}
