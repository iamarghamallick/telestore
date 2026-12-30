package com.argha.telestore.service;

import com.argha.telestore.entity.TelegramMedia;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;

@Service
public class VaultService {
    private final MongoTemplate db;
    private final TelegramService telegram;

    public VaultService(MongoTemplate db, TelegramService telegram) {
        this.db = db;
        this.telegram = telegram;
    }

    public record Settings(int version, String vaultId, String salt, String passwordBox, String recoveryBox) {}
    public record Setup(Settings settings, String verifier) {}
    public record Reset(String vaultId, String previousSalt, String salt, String passwordBox, String proof) {}
    public record Entry(String fileId, String wrappedKey, String metadata) {}

    // One insert-only vault per account. Never serialize the reset verifier or Telegram pointer to clients.
    @Document("private_vaults")
    record Vault(@Id String owner, Settings settings, String verifier) {}
    @Document("private_vault_files")
    record Stored(@Id String id, String owner, Entry entry, TelegramMedia pointer) {}

    public Settings settings(String owner) {
        Vault vault = db.findById(owner, Vault.class);
        return vault == null ? null : vault.settings();
    }

    public void create(String owner, Setup request) {
        Settings s = request.settings();
        require(s != null && s.version() == 1 && validId(s.vaultId()));
        bytes(s.salt(), 16);
        bytes(s.passwordBox(), 60);
        bytes(s.recoveryBox(), 60);
        bytes(request.verifier(), 32);
        db.insert(new Vault(owner, s, request.verifier()));
    }

    // Compare and swap the password envelope only. Even a stale reset cannot replace the recovery box.
    public void reset(String owner, Reset request) {
        require(validId(request.vaultId()));
        bytes(request.previousSalt(), 16);
        bytes(request.salt(), 16);
        bytes(request.passwordBox(), 60);
        byte[] proof = bytes(request.proof(), 32);
        String verifier;
        try {
            verifier = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(proof));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        var query = new Query(where("_id").is(owner).and("settings.vaultId").is(request.vaultId())
                .and("settings.salt").is(request.previousSalt()).and("verifier").is(verifier));
        var change = new Update().set("settings.salt", request.salt()).set("settings.passwordBox", request.passwordBox());
        if (db.updateFirst(query, change, Vault.class).getMatchedCount() != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Recovery failed. Reload the vault.");
    }

    public List<Entry> files(String owner) {
        return db.find(new Query(where("owner").is(owner)), Stored.class).stream().map(Stored::entry).toList();
    }

    public Entry upload(String owner, String vaultId, Entry entry, MultipartFile file) throws IOException {
        require(validId(entry.fileId()) && "vault.enc".equals(file.getOriginalFilename())
                && "application/octet-stream".equals(file.getContentType())
                && file.getSize() >= 28 && file.getSize() <= 20_000_000);
        validateEntry(owner, vaultId, entry);
        String id = owner + ":" + entry.fileId();
        if (db.exists(new Query(where("_id").is(id)), Stored.class))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "File already uploaded.");
        TelegramMedia pointer = telegram.uploadDocument(file);
        db.insert(new Stored(id, owner, entry, pointer));
        return entry;
    }

    public byte[] download(String owner, String id) {
        require(validId(id));
        Stored stored = db.findById(owner + ":" + id, Stored.class);
        if (stored == null || !owner.equals(stored.owner()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Vault file not found.");
        if (stored.pointer() == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "Chunk number required.");
        var file = telegram.getFile(stored.pointer().getFileId());
        return telegram.downloadFile(file.getFilePath());
    }

    void validateEntry(String owner, String vaultId, Entry entry) {
        bytes(entry.wrappedKey(), 60);
        require(entry.metadata() != null && entry.metadata().length() <= 8192 && decode(entry.metadata()).length > 28);
        Settings current = settings(owner);
        if (current == null || !current.vaultId().equals(vaultId))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Vault changed.");
    }

    static boolean validId(String value) {
        return value != null && value.matches("[0-9a-f]{32}");
    }

    private static byte[] bytes(String value, int size) {
        require(value != null && value.length() <= 80);
        byte[] raw = decode(value);
        require(raw.length == size);
        return raw;
    }

    private static byte[] decode(String value) {
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid vault encoding.");
        }
    }

    private static void require(boolean ok) {
        if (!ok) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid vault data.");
    }
}
