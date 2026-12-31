package com.argha.telestore.service;

import com.argha.telestore.entity.*;
import com.argha.telestore.service.EncryptedHistory.*;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EncryptedHistoryTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final DriveTransactions tx=mock(DriveTransactions.class);
    final TelegramService telegram=mock(TelegramService.class);
    final Instant now=Instant.parse("2026-12-01T00:00:00Z");
    final EncryptedHistory service=new EncryptedHistory(db,tx,telegram,Clock.fixed(now,ZoneOffset.UTC));
    final String file="f".repeat(32);
    final TelegramMedia first=mock(TelegramMedia.class),second=mock(TelegramMedia.class);
    final Media current=Media.builder().id(file).userId("alice").size(40L).folderId("sub")
            .encryption(new Media.Encryption("key",file,"second","owner-box")).additionalParts(List.of(second))
            .createdAt(now).encryptedThumbnail(new byte[50]).encryptedFolderKeys(Map.of("sub","sealed")).build();
    final Version old=new Version("previous","alice",file,EncryptedFolderPlan.keyVersion(current.getEncryption()),
            "first",20L,now.minusSeconds(120),"bob",now,List.of(first));

    EncryptedHistoryTest() {
        when(tx.write(any())).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        when(db.findOne(any(Query.class),eq(Media.class))).thenReturn(current);
        when(db.findOne(any(Query.class),eq(Version.class))).thenReturn(old);
    }

    @Test void restoreKeepsKeysArchivesDisplacedVersionAndRecordsAncestry() {
        var child=new Folder();
        child.setParentFolderId("root");
        when(db.findOne(any(Query.class),eq(Folder.class))).thenReturn(child,new Folder());
        service.restore("alice",file,"previous","second");
        assertEquals("first",current.getEncryption().metadata());
        assertEquals("owner-box",current.getEncryption().wrappedKey());
        assertEquals("sealed",current.getEncryptedFolderKeys().get("sub"));
        assertEquals(List.of(first),current.documents().toList());
        assertEquals(20L,current.getSize());
        assertNull(current.getEncryptedThumbnail());
        var archived=ArgumentCaptor.forClass(Version.class);
        verify(db).insert(archived.capture());
        assertEquals(List.of(second),archived.getValue().parts());
        assertEquals("second",archived.getValue().metadata());
        verify(db).remove(old);
        var event=ArgumentCaptor.forClass(Event.class);
        verify(db).insert(event.capture());
        assertEquals(Set.of("root","sub"),event.getValue().folders());
        assertEquals("RESTORED",event.getValue().action());
        verifyNoInteractions(telegram);
    }

    @Test void rejectsConcurrentEditAndUnavailableVersionBeforeWriting() {
        assertThrows(ResponseStatusException.class,()->service.restore("alice",file,"previous","stale"));
        when(db.findOne(any(Query.class),eq(Version.class))).thenReturn(null);
        assertThrows(ResponseStatusException.class,()->service.restore("alice",file,"missing","second"));
        verify(db,never()).save(any(Media.class));
        verify(db,never()).insert(any(Version.class));
    }

    @Test void enforcesOwnerAndLiveFileBeforeServingAnyBytes() {
        when(db.findOne(any(Query.class),eq(Media.class))).thenReturn(null);
        assertThrows(ResponseStatusException.class,()->service.part("eve",file,"previous",0));
        var match=ArgumentCaptor.forClass(Query.class);
        verify(db).findOne(match.capture(),eq(Media.class));
        var query=match.getValue().getQueryObject();
        assertEquals("eve",query.get("userId"));
        assertTrue(query.containsKey("trashId"));
        assertEquals(file,query.get("encryption.fileId"));
        assertThrows(ResponseStatusException.class,()->service.list("eve","root",true));
        verifyNoInteractions(telegram);
    }

    @Test void listingsAreScopedToFileAndKeyAndExcludePointers() {
        when(db.find(any(Query.class),eq(Version.class))).thenReturn(List.of(old));
        var result=service.list("alice",file,false);
        assertEquals("first",result.versions().getFirst().metadata());
        assertFalse(result.toString().contains("owner-box"));
        var match=ArgumentCaptor.forClass(Query.class);
        verify(db).find(match.capture(),eq(Version.class));
        var query=match.getValue().getQueryObject();
        assertEquals(file,query.get("file"));
        assertEquals("alice",query.get("owner"));
        assertEquals(old.keyVersion(),query.get("keyVersion"));
        assertEquals(0,match.getValue().getFieldsObject().get("parts"));
    }

    @Test void ownerUploadCannotReplaceAnotherUsersFileOrCreateUnscopedContent() {
        var acl=new AccountSharing(db,mock(AccountEncryptionService.class),mock(EncryptedUploads.class),
                tx,Clock.systemUTC(),mock(EmailService.class),"");
        assertThrows(ResponseStatusException.class,()->acl.editor("bob",null,"owner",file,"second"));
        assertThrows(ResponseStatusException.class,()->acl.editor("alice",null,"owner",file,null));
        assertSame(current,acl.editor("alice",null,"owner",file,"second").media());
    }
}
