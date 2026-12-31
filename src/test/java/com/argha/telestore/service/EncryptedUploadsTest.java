package com.argha.telestore.service;

import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.EncryptedUploads.*;
import com.argha.telestore.service.VaultService.Entry;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EncryptedUploadsTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final TelegramService telegram=mock(TelegramService.class);
    final DriveTransactions tx=mock(DriveTransactions.class);
    final AccountEncryptionService accounts=mock(AccountEncryptionService.class);
    final EncryptedUploads service=new EncryptedUploads(db,telegram,accounts,tx,Clock.systemUTC());
    final String file="f".repeat(32), id="alice:"+file, key="a".repeat(32);
    final Entry entry=new Entry(file,"A".repeat(80),"B".repeat(80));
    final Start request=new Start(key,"parent",entry,VaultChunks.CHUNK+3);
    final TelegramMedia first=new TelegramMedia(1L,2L,"first","1"),last=new TelegramMedia(1L,3L,"last","2");

    EncryptedUploadsTest(){
        when(accounts.settings("alice")).thenReturn(new AccountEncryptionService.Settings(1,"alice",key,"salt","pw","backup"));
        when(tx.write(any())).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        when(tx.touchParent("alice","parent")).thenReturn(true);
    }
    Upload pending(Map<String,TelegramMedia> parts) {
        var result=new Upload(id,"alice",request,parts,Map.of());
        when(db.findById(id,Upload.class)).thenReturn(result);
        return result;
    }
    @Test void rejectsWrongAccountKeyAndForeignFolder(){
        assertThrows(ResponseStatusException.class,()->service.start("bob",request));
        assertThrows(ResponseStatusException.class,()->service.start("alice",new Start("other",null,entry,5)));
        assertThrows(ResponseStatusException.class,()->service.start("alice",request));
        verify(db,never()).insert(any(Upload.class));
    }
    @Test void resumePreservesDestinationAndRequiresAllParts(){
        pending(Map.of("p1",last));
        var progress=service.start("alice",request);
        assertEquals(List.of(1),progress.received());
        assertEquals("parent",progress.folderId());
        assertThrows(ResponseStatusException.class,()->service.start("alice",new Start(key,null,entry,request.size())));
        assertThrows(ResponseStatusException.class,()->service.finish("alice",file));
        verify(db,never()).insert(any(Media.class));
    }
    @Test void commitsInOrderAndKeepsPointersAndNamesPrivate(){
        var upload=pending(Map.of("p1",last,"p0",first));
        assertEquals(entry,service.finish("alice",file));
        var saved=ArgumentCaptor.forClass(Media.class);
        verify(db).insert(saved.capture());
        verify(db).remove(upload);
        var media=saved.getValue();
        assertEquals(List.of(first,last),media.documents().toList());
        assertNull(media.getMedia());
        assertEquals("Encrypted file",media.getFilename());
        assertEquals("parent",media.getFolderId());
        assertEquals(key,media.getEncryption().keyId());
        assertEquals(entry.wrappedKey(),media.getEncryption().wrappedKey());
        when(db.findById(id,Upload.class)).thenReturn(null);
        when(db.findOne(any(Query.class),eq(Media.class))).thenReturn(media);
        assertEquals(entry,service.finish("alice",file));
        assertTrue(service.start("alice",request).complete());
        verify(db,times(1)).insert(any(Media.class));
    }
    @Test void invalidChunkOrDuplicateCannotCreateTelegramMessages() throws Exception {
        var upload=pending(Map.of("p1",last));
        when(db.findOne(any(Query.class),eq(Upload.class))).thenReturn(upload);
        var wrong=new MockMultipartFile("file","photo.jpg","application/octet-stream",new byte[31]);
        assertThrows(ResponseStatusException.class,()->service.upload("alice",file,1,wrong));
        var correct=new MockMultipartFile("file","vault.enc","application/octet-stream",new byte[31]);
        assertThrows(ResponseStatusException.class,()->service.upload("alice",file,0,correct));
        service.upload("alice",file,1,correct);
        verifyNoInteractions(telegram);
    }
    @Test void thumbnailsAreBoundedAndRestrictedToLiveEncryptedFiles(){
        byte[] bytes=new byte[128];
        assertThrows(ResponseStatusException.class,()->service.saveThumbnail("alice",file,new byte[28]));
        assertThrows(ResponseStatusException.class,()->service.saveThumbnail("alice",file,new byte[EncryptedUploads.MAX_THUMBNAIL+1]));
        verifyNoInteractions(db);
        var update=mock(com.mongodb.client.result.UpdateResult.class);
        when(db.updateFirst(any(Query.class),any(org.springframework.data.mongodb.core.query.Update.class),eq(Media.class))).thenReturn(update);
        when(update.getMatchedCount()).thenReturn(0L,1L);
        assertThrows(ResponseStatusException.class,()->service.saveThumbnail("bob",file,bytes));
        service.saveThumbnail("alice",file,bytes);
        var queries=ArgumentCaptor.forClass(Query.class);
        verify(db,times(2)).updateFirst(queries.capture(),any(org.springframework.data.mongodb.core.query.Update.class),eq(Media.class));
        var filter=queries.getValue().getQueryObject();
        assertEquals("alice",filter.get("userId"));
        assertEquals(file,filter.get("encryption.fileId"));
        assertTrue(filter.containsKey("trashId"));
        assertNull(filter.get("trashId"));
    }

    @Test void readsOnlyTheEncryptedThumbnail(){
        when(db.findOne(any(Query.class),eq(Media.class))).thenReturn(null,Media.builder().build(),
                Media.builder().encryptedThumbnail(new byte[100]).build());
        assertThrows(ResponseStatusException.class,()->service.thumbnail("bob",file));
        assertNull(service.thumbnail("alice",file));
        assertEquals(100,service.thumbnail("alice",file).length);
        var query=ArgumentCaptor.forClass(Query.class);
        verify(db,times(3)).findOne(query.capture(),eq(Media.class));
        assertEquals("bob",query.getAllValues().getFirst().getQueryObject().get("userId"));
        assertEquals(Set.of("encryptedThumbnail"),query.getValue().getFieldsObject().keySet());
        verifyNoInteractions(telegram);
    }

    @Test void refusesDeletedDestinationAndForeignReads(){
        pending(Map.of("p0",first,"p1",last));
        when(tx.touchParent("alice","parent")).thenReturn(false);
        assertThrows(ResponseStatusException.class,()->service.finish("alice",file));
        assertThrows(ResponseStatusException.class,()->service.download("bob",file,0));
        verify(db,never()).insert(any(Media.class));
        verifyNoInteractions(telegram);
    }
}
