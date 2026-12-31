package com.argha.telestore.service;

import com.argha.telestore.service.AccountEncryptionService.*;
import com.mongodb.client.result.UpdateResult;
import java.security.MessageDigest;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccountEncryptionServiceTest {
    private final MongoTemplate db = mock(MongoTemplate.class);
    private final AccountEncryptionService service = new AccountEncryptionService(db);
    private final Settings settings = new Settings(1,"alice","a".repeat(32),box(16,1),box(60,2),box(60,3));
    private final String verifier = box(32,4);
    private static String box(int n, int seed) {
        byte[] bytes = new byte[n];
        bytes[0] = (byte)seed;
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test void createsOnceAndOnlyReturnsOwnerSettings() {
        var record = new AccountKeys("alice",settings,verifier);
        service.create("alice",new Setup(settings,verifier));
        verify(db).insert(record);
        when(db.findById("alice",AccountKeys.class)).thenReturn(record);
        assertEquals(settings,service.settings("alice"));
        assertNull(service.settings("bob"));
    }

    @Test void rejectsForeignAccountOrInvalidBox() {
        assertThrows(ResponseStatusException.class,()->service.create("bob",new Setup(settings,verifier)));
        var bad = new Settings(1,"alice",settings.keyId(),settings.salt(),"bad",settings.recoveryBox());
        assertThrows(ResponseStatusException.class,()->service.create("alice",new Setup(bad,verifier)));
        assertThrows(ResponseStatusException.class,()->service.create("alice",new Setup(settings,"secret")));
        verifyNoInteractions(db);
    }

    @Test void rotatesOnlyPasswordAndProofWithOwnerAndRevisionCheck() throws Exception {
        var change = new Rewrap(settings.keyId(),settings.salt(),box(16,5),box(60,6),box(32,7),box(32,8));
        String hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(Base64.getDecoder().decode(change.proof())));
        when(db.updateFirst(any(Query.class),any(Update.class),eq(AccountKeys.class)))
                .thenReturn(UpdateResult.acknowledged(1,1L,null), UpdateResult.acknowledged(0,0L,null));
        service.rewrap("alice",change);
        verify(db).updateFirst(argThat((Query q)->{
            var d=q.getQueryObject();
            return "alice".equals(d.get("_id")) && settings.keyId().equals(d.get("settings.keyId"))
                && settings.salt().equals(d.get("settings.salt")) && hash.equals(d.get("verifier"));
        }),argThat((Update u)->{
            var d=u.getUpdateObject().get("$set",org.bson.Document.class);
            return d.size()==3 && change.salt().equals(d.get("settings.salt"))
                && change.passwordBox().equals(d.get("settings.passwordBox"))
                && change.verifier().equals(d.get("verifier"));
        }),eq(AccountKeys.class));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->service.rewrap("alice",change)).getStatusCode().value());
    }
}
