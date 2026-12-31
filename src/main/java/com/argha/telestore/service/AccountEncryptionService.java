package com.argha.telestore.service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class AccountEncryptionService {
    public record Settings(int version, String accountId, String keyId, String salt,
                           String passwordBox, String recoveryBox) {}
    public record Setup(Settings settings, String verifier) {}
    public record Rewrap(String keyId, String previousSalt, String salt, String passwordBox,
                         String proof, String verifier) {}

    @Document("account_encryption_keys")
    record AccountKeys(@Id String owner, Settings settings, String verifier) {}

    private final MongoTemplate db;

    public AccountEncryptionService(MongoTemplate db) {
        this.db = db;
    }

    public Settings settings(String owner) {
        AccountKeys keys = db.findById(owner, AccountKeys.class);
        return keys == null ? null : keys.settings();
    }

    public void create(String owner, Setup setup) {
        Settings s = setup.settings();
        if (s == null || s.version() != 1 || !owner.equals(s.accountId())) throw invalid();
        validate(s.keyId(), s.salt(), s.passwordBox(), setup.verifier());
        decode(s.recoveryBox(), 60);
        if (s.passwordBox().equals(s.recoveryBox())) throw invalid();
        // Insert only. A second device must never replace existing keys during setup.
        db.insert(new AccountKeys(owner, s, setup.verifier()));
    }

    public void rewrap(String owner, Rewrap change) {
        validate(change.keyId(), change.salt(), change.passwordBox(), change.verifier());
        decode(change.previousSalt(), 16);
        if (change.previousSalt().equals(change.salt())) throw invalid();
        String currentVerifier;
        try {
            byte[] proof = decode(change.proof(), 32);
            currentVerifier = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(proof));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        if (currentVerifier.equals(change.verifier())) throw invalid();
        // Require proof of the current master key and rotate the verifier atomically.
        var match = query(where("_id").is(owner).and("settings.keyId").is(change.keyId())
                .and("settings.salt").is(change.previousSalt()).and("verifier").is(currentVerifier));
        var update = new Update().set("settings.salt", change.salt())
                .set("settings.passwordBox", change.passwordBox()).set("verifier", change.verifier());
        if (db.updateFirst(match, update, AccountKeys.class).getMatchedCount() != 1)
            throw new ResponseStatusException(CONFLICT);
    }

    private static void validate(String id, String salt, String box, String verifier) {
        if (id == null || !id.matches("[0-9a-f]{32}")) throw invalid();
        decode(salt, 16);
        decode(box, 60);
        decode(verifier, 32);
    }

    private static byte[] decode(String value, int length) {
        if (value == null || value.length() != 4 * ((length + 2) / 3)) throw invalid();
        try {
            byte[] bytes = Base64.getDecoder().decode(value);
            if (bytes.length != length || !Base64.getEncoder().encodeToString(bytes).equals(value))
                throw invalid();
            return bytes;
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(BAD_REQUEST);
    }
}
