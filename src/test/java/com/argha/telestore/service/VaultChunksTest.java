package com.argha.telestore.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.VaultChunks.Manifest;
import com.argha.telestore.service.VaultService.Entry;
import com.mongodb.client.result.UpdateResult;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

class VaultChunksTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final TelegramService telegram=mock(TelegramService.class);
    final VaultService vault=mock(VaultService.class);
    final VaultChunks service=new VaultChunks(db,vault,telegram);
    final String file="a".repeat(32), id="alice:"+file;
    final Entry entry=new Entry(file,"box","metadata");
    final TelegramMedia pointer=new TelegramMedia(1L,2L,"encrypted","unique");
    final MockMultipartFile last=new MockMultipartFile("file","vault.enc","application/octet-stream",new byte[31]);

    Manifest manifest(boolean ready) {
        return new Manifest(id,"alice",entry,VaultChunks.CHUNK+3L,2,
                ready?Map.of("p0",pointer,"p1",pointer):Map.of("p0",pointer),Map.of(),ready?2:1,false,false);
    }

    @Test void validatesBoundariesWithLongOffsets(){
        assertEquals(28,VaultChunks.length(0,0));
        assertEquals(31,VaultChunks.length(VaultChunks.CHUNK+3L,1));
        assertEquals(VaultChunks.CHUNK+28,VaultChunks.length(1L<<36,16383));
        assertThrows(ResponseStatusException.class,()->VaultChunks.length(1L<<36,16384));
        assertThrows(ResponseStatusException.class,()->VaultChunks.length(1,-1));
        assertThrows(ResponseStatusException.class,()->service.start("alice",new VaultChunks.Start("v",entry,(1L<<36)+1)));
    }

    @Test void resumeUsesExactEnvelopeAndRejectsPartialCommit(){
        when(db.findById(id,Manifest.class)).thenReturn(manifest(false));
        var start=new VaultChunks.Start("v",entry,VaultChunks.CHUNK+3L);
        assertEquals(List.of(0),service.start("alice",start).received());
        assertThrows(ResponseStatusException.class,()->service.start("alice",new VaultChunks.Start("v",entry,10)));
        assertThrows(ResponseStatusException.class,()->service.finish("alice",file));
        assertThrows(ResponseStatusException.class,()->service.finish("bob",file));
        verify(db,never()).insert(any(VaultService.Stored.class));
    }

    @Test void duplicateAndInvalidPartsNeverReachTelegram() throws Exception {
        when(db.findOne(any(Query.class),eq(Manifest.class))).thenReturn(manifest(true));
        service.upload("alice",file,1,last);
        assertThrows(ResponseStatusException.class,()->service.upload("alice",file,0,last));
        assertThrows(ResponseStatusException.class,()->service.upload("bob",file,1,last));
        assertThrows(ResponseStatusException.class,()->service.download("alice",file,1));
        verifyNoInteractions(telegram);
    }

    @Test void savesOnlyOnceUnderLeaseAndPublishesOnlyAfterAllParts() throws Exception {
        when(db.findOne(any(Query.class),eq(Manifest.class))).thenReturn(manifest(false));
        when(db.updateFirst(any(Query.class),any(Update.class),eq(Manifest.class)))
                .thenReturn(UpdateResult.acknowledged(1L,1L,null));
        when(telegram.uploadDocument(last)).thenReturn(pointer);
        service.upload("alice",file,1,last);
        verify(db).updateFirst(any(Query.class),argThat((Update u)->u.modifies("parts.p1") && u.modifies("received")),eq(Manifest.class));
        when(db.findById(id,Manifest.class)).thenReturn(manifest(true));
        assertEquals(entry,service.finish("alice",file));
        verify(db).insert(new VaultService.Stored(id,"alice",entry,null));
    }

    @Test void cancelOnlyRemovesUnsealedSessions(){
        when(db.findAndRemove(any(Query.class),eq(Manifest.class))).thenReturn(manifest(false));
        service.cancel("alice",file);
        verify(db).findAndRemove(argThat((Query q)->id.equals(q.getQueryObject().get("_id"))
                && Boolean.FALSE.equals(q.getQueryObject().get("sealed"))),eq(Manifest.class));
        verify(telegram).removeMessages(argThat(items->items.size()==1 && pointer.equals(items.getFirst().getMedia())));
    }
}
