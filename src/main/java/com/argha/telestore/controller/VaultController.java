package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.VaultService;
import com.argha.telestore.service.VaultChunks;
import com.argha.telestore.service.VaultMoves;
import com.argha.telestore.service.VaultRestore;
import com.argha.telestore.service.VaultService.*;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/vault")
public class VaultController {
    private final VaultService vault;

    private final VaultChunks chunks;

    private final VaultMoves moves;

    private final VaultRestore restore;

    public VaultController(VaultService vault, VaultChunks chunks, VaultMoves moves, VaultRestore restore) {
        this.restore=restore;
        this.moves=moves;
        this.chunks = chunks;
        this.vault = vault;
    }

    // The global fallback echoes exception messages, which can contain Telegram URLs or database values.
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    public ResponseEntity<Void> status(org.springframework.web.server.ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).build();
    }

    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public void duplicate() {}

    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class,
            org.springframework.web.multipart.support.MissingServletRequestPartException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public void invalidRequest() {}

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public void storageError() {}

    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping
    public Settings settings(@AuthenticationPrincipal CustomUserDetails user) {
        return vault.settings(user.getUserId());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public void create(@AuthenticationPrincipal CustomUserDetails user, @RequestBody Setup request) {
        vault.create(user.getUserId(), request);
    }

    @PutMapping("/password")
    public void recover(@AuthenticationPrincipal CustomUserDetails user, @RequestBody Reset request) {
        vault.reset(user.getUserId(), request);
    }

    @GetMapping("/files")
    public List<Entry> files(@AuthenticationPrincipal CustomUserDetails user) {
        return vault.files(user.getUserId());
    }

    @PostMapping("/files")
    public Entry upload(@AuthenticationPrincipal CustomUserDetails user, @RequestParam String vaultId,
            @RequestParam String fileId, @RequestParam String wrappedKey, @RequestParam String metadata,
            @RequestParam MultipartFile file) throws IOException {
        return vault.upload(user.getUserId(), vaultId, new Entry(fileId, wrappedKey, metadata), file);
    }

    @PostMapping(value="/restore/{batch}/{fileId}/{part}", produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] stage(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String batch,
            @PathVariable String fileId, @PathVariable int part, @RequestParam MultipartFile file) throws IOException {
        return restore.stage(user.getUserId(),batch,fileId,part,file);
    }

    @PostMapping("/restore/commit")
    public List<String> restore(@AuthenticationPrincipal CustomUserDetails user,
            @RequestBody VaultRestore.Commit request) {
        return restore.commit(user.getUserId(),request);
    }

    @DeleteMapping("/restore/{batch}")
    public void cancelRestore(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String batch) {
        restore.cancel(user.getUserId(),batch);
    }

    @PostMapping("/moves/plan")
    public VaultMoves.Plan plan(@AuthenticationPrincipal CustomUserDetails user,
            @RequestBody VaultMoves.Selection selection) {
        return moves.plan(user.getUserId(), selection);
    }

    @GetMapping("/moves")
    public VaultMoves.State state(@AuthenticationPrincipal CustomUserDetails user) {
        return moves.state(user.getUserId());
    }

    @PostMapping("/moves/begin")
    public void beginMove(@AuthenticationPrincipal CustomUserDetails user,@RequestBody VaultMoves.Begin begin) {
        moves.begin(user.getUserId(),begin);
    }

    @DeleteMapping("/moves/{batch}")
    public List<String> cancelMove(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String batch) {
        return moves.cancel(user.getUserId(),batch);
    }

    @PostMapping("/moves/{batch}/{file}")
    public VaultMoves.Ready prepareMove(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String batch,
            @PathVariable String file,@RequestBody Entry entry) {
        return moves.prepare(user.getUserId(),batch,file,entry);
    }

    @GetMapping(value="/moves/{batch}/{file}/source/{part}", produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] original(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String batch,
            @PathVariable String file,@PathVariable int part) {
        return moves.original(user.getUserId(),batch,file,part);
    }

    @GetMapping(value="/moves/{batch}/{file}/read/{part}", produces=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public byte[] read(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String batch,
            @PathVariable String file,@PathVariable int part) {
        return moves.read(user.getUserId(),batch,file,part);
    }

    @PostMapping("/moves/{batch}/{file}/verify/{part}")
    public void verify(@AuthenticationPrincipal CustomUserDetails user,@PathVariable String batch,
            @PathVariable String file,@PathVariable int part,@RequestBody VaultMoves.Digest proof) {
        moves.verify(user.getUserId(),batch,file,part,proof);
    }

    @PostMapping("/moves/commit")
    public List<String> commit(@AuthenticationPrincipal CustomUserDetails user,
            @RequestBody VaultMoves.Commit request) {
        return moves.commit(user.getUserId(), request);
    }

    @PostMapping("/moves/cleanup/{id}")
    public boolean cleanup(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        return moves.cleanup(user.getUserId(), id);
    }

    @GetMapping("/uploads")
    public List<VaultChunks.Progress> pending(@AuthenticationPrincipal CustomUserDetails user) {
        return chunks.pending(user.getUserId());
    }

    @PostMapping("/uploads")
    public VaultChunks.Progress start(@AuthenticationPrincipal CustomUserDetails user,
            @RequestBody VaultChunks.Start request) {
        return chunks.start(user.getUserId(), request);
    }

    @PostMapping("/uploads/{id}/{index}")
    public void part(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id,
            @PathVariable int index, @RequestParam MultipartFile file) throws IOException {
        chunks.upload(user.getUserId(), id, index, file);
    }

    @PostMapping("/uploads/{id}/complete")
    public Entry finish(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        return chunks.finish(user.getUserId(), id);
    }

    @DeleteMapping("/uploads/{id}")
    public void cancel(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id) {
        chunks.cancel(user.getUserId(), id);
    }

    @GetMapping("/files/{id}")
    public ResponseEntity<byte[]> download(@AuthenticationPrincipal CustomUserDetails user, @PathVariable String id,
            @RequestParam(required = false) Integer part) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=vault.enc")
                .body(part == null ? vault.download(user.getUserId(), id) : chunks.download(user.getUserId(), id, part));
    }
}
