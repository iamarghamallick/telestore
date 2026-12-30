package com.argha.telestore.controller;

import com.argha.telestore.dto.ApiResponse;
import com.argha.telestore.dto.ApiResponseCode;
import com.argha.telestore.dto.media.UpdateMediaRequest;
import com.argha.telestore.entity.Media;
import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.MediaService;

import jakarta.validation.Valid;

import org.springframework.data.domain.Page;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

@RestController
@RequestMapping("/api/media")
public class MediaController {

    private final MediaService mediaService;

    public MediaController(MediaService mediaService) {
        this.mediaService = mediaService;
    }

    @PostMapping("/upload")
    public ResponseEntity<Media> upload(@RequestParam("file") MultipartFile file,
            @RequestParam(value = "folderId", required = false) String folderId) throws IOException {

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();

        String userId = userDetails.getUserId();
        Media media = mediaService.upload(userId, file, folderId);
        return ResponseEntity.ok(media);
    }

    // @GetMapping
    // public ResponseEntity<List<Media>> getAllMedia() {
    // List<Media> media = mediaService.getAllMedia();
    // return ResponseEntity.ok(media);
    // }

    @GetMapping
    public ResponseEntity<Page<Media>> getMedia(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String folderId,
            @RequestParam(defaultValue = "false") boolean allFolders,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "createdAt") String sortBy,
            @RequestParam(defaultValue = "desc") String sortDir,
            @RequestParam(required = false) String library) {

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();

        String userId = userDetails.getUserId();

        Page<Media> media = mediaService.searchMedia(
                userId,
                q,
                type,
                folderId,
                allFolders,
                page,
                size,
                sortBy,
                sortDir,
                library);

        return ResponseEntity.ok(media);
    }

    @GetMapping("/{id}")
    public ResponseEntity<Media> getMedia(@PathVariable String id) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();

        String userId = userDetails.getUserId();

        Media media = mediaService.getById(userId, id);
        return ResponseEntity.ok(media);
    }

    @GetMapping("/{id}/download")
    public void download(@PathVariable String id, jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();

        String userId = userDetails.getUserId();

        Media media = mediaService.getById(userId, id);

        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, org.springframework.http.ContentDisposition
                .attachment().filename(media.getFilename().replaceAll("[\\p{Cntrl}]", "_"),
                        java.nio.charset.StandardCharsets.UTF_8).build().toString());
        response.setContentType(media.getMimeType() == null ? "application/octet-stream" : media.getMimeType());
        response.setContentLengthLong(media.getSize());
        mediaService.writeContent(media, response.getOutputStream());
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Media> updateFile(@PathVariable String id, @Valid @RequestBody UpdateMediaRequest request) {

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();

        String userId = userDetails.getUserId();

        Media updatedMedia = mediaService.updateMedia(userId, id, request);
        return ResponseEntity.ok(updatedMedia);
    }

    @PostMapping("/{id}/trash")
    public ResponseEntity<Void> moveToTrash(@PathVariable String id,
            @org.springframework.security.core.annotation.AuthenticationPrincipal CustomUserDetails user) {
        mediaService.deleteFile(user.getUserId(), id);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse> deleteFile(@PathVariable String id) {

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();

        String userId = userDetails.getUserId();

        mediaService.deleteFile(userId, id);

        ApiResponse response = new ApiResponse(204, ApiResponseCode.SUCCESS, "File moved to Trash");

        return ResponseEntity.status(HttpStatus.NO_CONTENT).body(response);
    }
}
