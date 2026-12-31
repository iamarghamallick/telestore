package com.argha.telestore.controller;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.FolderUploads;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
public class FolderUploadsController {
    private final FolderUploads uploads;
    public FolderUploadsController(FolderUploads uploads){this.uploads=uploads;}

    @PostMapping("/api/folder/upload-tree")
    public List<Folder> create(@AuthenticationPrincipal CustomUserDetails user,
                               @RequestBody FolderUploads.Tree tree) {
        return uploads.create(user.getUserId(),tree);
    }
}
