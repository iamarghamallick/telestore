package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.StandardUploads;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/media/uploads")
public class StandardUploadsController {
    private final StandardUploads uploads;
    public StandardUploadsController(StandardUploads uploads){this.uploads=uploads;}

    @ModelAttribute
    public void noCache(HttpServletResponse response){
        response.setHeader(HttpHeaders.CACHE_CONTROL,"private, no-store");
    }
    @GetMapping
    public List<StandardUploads.Progress> pending(@AuthenticationPrincipal CustomUserDetails user){
        return uploads.pending(user.getUserId());
    }
    @PostMapping
    public StandardUploads.Progress start(@AuthenticationPrincipal CustomUserDetails user,
                                          @RequestBody StandardUploads.Start request){
        return uploads.start(user.getUserId(),request);
    }
    @PostMapping("/{id}/parts/{part}")
    public void upload(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String id,
                       @PathVariable int part,@RequestParam("file") MultipartFile body) throws IOException {
        uploads.part(user.getUserId(),id,part,body);
    }
    @PostMapping("/{id}/finish")
    public void finish(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String id){
        uploads.finish(user.getUserId(),id);
    }
    @DeleteMapping("/{id}")
    public void cancel(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String id){
        uploads.cancel(user.getUserId(),id);
    }
}
