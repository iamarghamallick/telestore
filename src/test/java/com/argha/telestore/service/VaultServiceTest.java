package com.argha.telestore.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.argha.telestore.dto.telegram.TelegramFile;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.VaultService.*;
import com.mongodb.client.result.UpdateResult;
import java.security.MessageDigest;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

class VaultServiceTest {
    final MongoTemplate db = mock(MongoTemplate.class);
    final TelegramService telegram = mock(TelegramService.class);
    final VaultService vault = new VaultService(db, telegram);
    final String id = "a".repeat(32);
    final Settings settings = new Settings(1, id, encoded(16), encoded(60), encoded(60));
    final Entry entry = new Entry(id, encoded(60), encoded(48));
    static String encoded(int length) { return Base64.getEncoder().encodeToString(new byte[length]); }

    @Test void setupInsertsOnceAndResetOnlyUpdatesPasswordEnvelope() throws Exception {
        String verifier = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(new byte[32]));
        vault.create("alice", new Setup(settings, verifier));
        verify(db).insert(new Vault("alice", settings, verifier));
        assertThrows(ResponseStatusException.class, () -> vault.create("bob", new Setup(settings, "invalid")));
        when(db.updateFirst(any(Query.class), any(Update.class), eq(Vault.class)))
                .thenReturn(UpdateResult.acknowledged(0L, 0L, null));
        assertThrows(ResponseStatusException.class, () -> vault.reset("alice",
                new Reset(id, settings.salt(), encoded(16), encoded(60), encoded(32))));
        verify(db).updateFirst(argThat((Query q) -> {
            var fields = q.getQueryObject();
            return verifier.equals(fields.get("verifier")) && "alice".equals(fields.get("_id"))
                    && id.equals(fields.get("settings.vaultId")) && settings.salt().equals(fields.get("settings.salt"));
        }), argThat((Update u) -> u.getUpdateObject().get("$set", org.bson.Document.class).keySet()
                .equals(java.util.Set.of("settings.passwordBox","settings.salt"))), eq(Vault.class));
    }

    @Test void uploadRequiresVaultAndOpaqueFilename() throws Exception {
        var file = new MockMultipartFile("file","vault.enc","application/octet-stream",new byte[35]);
        assertThrows(ResponseStatusException.class, () -> vault.upload("alice",id,entry,file));
        when(db.findById("alice",Vault.class)).thenReturn(new Vault("alice",settings,encoded(32)));
        var bad = new MockMultipartFile("file","photo.png","image/png",new byte[35]);
        assertThrows(ResponseStatusException.class, () -> vault.upload("alice",id,entry,bad));
        verifyNoInteractions(telegram);
        var pointer = new TelegramMedia(1L,2L,"opaque","unique");
        when(telegram.uploadDocument(file)).thenReturn(pointer);
        assertEquals(entry,vault.upload("alice",id,entry,file));
        verify(db).insert(new Stored("alice:"+id,"alice",entry,pointer));
    }

    @Test void anotherAccountCannotReadFile() {
        var pointer = new TelegramMedia(1L,2L,"opaque","unique");
        when(db.findById("alice:"+id,Stored.class)).thenReturn(new Stored("alice:"+id,"alice",entry,pointer));
        assertThrows(ResponseStatusException.class, () -> vault.download("bob",id));
        verifyNoInteractions(telegram);
        var remote = new TelegramFile();
        remote.setFilePath("docs/1");
        when(telegram.getFile("opaque")).thenReturn(remote);
        when(telegram.downloadFile("docs/1")).thenReturn(new byte[]{1,2});
        assertArrayEquals(new byte[]{1,2},vault.download("alice",id));
    }
}
