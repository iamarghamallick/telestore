package com.argha.telestore.service;

import com.argha.telestore.entity.*;
import com.argha.telestore.service.DriveConversions.*;
import com.argha.telestore.service.impl.TelegramServiceImpl;
import com.mongodb.client.result.DeleteResult;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DriveConversionsTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final DriveTransactions tx=mock(DriveTransactions.class);
    final TelegramServiceImpl telegram=mock(TelegramServiceImpl.class);
    final AccountEncryptionService accounts=mock(AccountEncryptionService.class);
    final DriveConversions service=new DriveConversions(db,telegram,tx,accounts,mock(VaultMoves.class),Clock.systemUTC());
    final String file="a".repeat(24), key="b".repeat(32);
    final VaultService.Entry entry=new VaultService.Entry(file+"00000000","A".repeat(80),"B".repeat(80));
    final TelegramMedia original=new TelegramMedia(1L,1L,"one","1"),copy=new TelegramMedia(1L,2L,"two","2");
    final Media media=Media.builder().id(file).userId("alice").folderId("work").starred(true)
            .filename("pic.jpg").mimeType("image/jpeg").size(5L).media(original).sharing(Sharing.RESTRICTED).build();

    DriveConversionsTest() {
        when(accounts.settings("alice")).thenReturn(new AccountEncryptionService.Settings(1,"alice",key,"salt","pw","backup"));
        when(tx.write(any())).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        when(db.findOne(any(Query.class),eq(Media.class))).thenReturn(media);
        when(db.remove(any(Query.class),eq(Job.class))).thenReturn(DeleteResult.acknowledged(1));
    }
    void stage(boolean encrypt,boolean verified) {
        var ticket=new Ticket("token",key,encrypt,DriveConversions.describe(media));
        var job=new Job("alice:"+file,"alice",ticket,entry,Map.of("p0",new Part(copy,"digest")),
                Map.of("p0","hash"),Map.of("p0",true),Map.of("p0",verified));
        when(db.findOne(any(Query.class),eq(Job.class))).thenReturn(job);
    }
    @Test void swapsOnlyAfterVerificationAndQueuesOldPointer() {
        stage(true,true);
        service.finish("alice","token",new Finish(entry,null,null));
        assertEquals(file,media.getId());
        assertTrue(media.getStarred());
        assertEquals("work",media.getFolderId());
        assertNull(media.getSharing());
        assertNull(media.getMedia());
        assertEquals(List.of(copy),media.documents().toList());
        assertEquals(EncryptedUploads.cryptoId(file),media.getEncryption().fileId());
        var order=inOrder(db);
        order.verify(db).save(media);
        order.verify(db).remove(any(Query.class),eq(Job.class));
        order.verify(db).insert(argThat((Collection<VaultMoves.Cleanup> list)->list.size()==1 &&
                list.iterator().next().messageId().equals(1L)),eq(VaultMoves.Cleanup.class));
        verifyNoInteractions(telegram);
    }
    @Test void restoresStandardFileAndDropsEncryptedThumbnail() {
        media.setMedia(null);
        media.setAdditionalParts(List.of(original));
        media.setEncryption(new Media.Encryption(key,entry.fileId(),entry.metadata(),entry.wrappedKey()));
        media.setEncryptedThumbnail(new byte[128]);
        stage(false,true);
        service.finish("alice","token",new Finish(entry,"movie.mp4","video/mp4"));
        assertNull(media.getEncryptedThumbnail());
        assertNull(media.getEncryption());
        assertEquals(copy,media.getMedia());
        assertEquals("mp4",media.getExtension());
        assertEquals(MediaType.VIDEO,media.getMediaType());
        assertEquals(file,media.getId());
    }
    @Test void refusesMissingProofOrConcurrentSourceChange() {
        stage(true,false);
        assertThrows(ResponseStatusException.class,()->service.finish("alice","token",new Finish(entry,null,null)));
        stage(true,true);
        media.setFilename("renamed.jpg");
        assertThrows(ResponseStatusException.class,()->service.finish("alice","token",new Finish(entry,null,null)));
        verify(db,never()).save(any(Media.class));
        verify(db,never()).insert(anyCollection(),eq(VaultMoves.Cleanup.class));
        verifyNoInteractions(telegram);
    }
    @Test void corruptReadBackDoesNotMarkPartRead() {
        stage(true,false);
        var remote=new com.argha.telestore.dto.telegram.TelegramFile();
        remote.setFilePath("test");
        when(telegram.getFile("two")).thenReturn(remote);
        when(telegram.downloadPart("test",0,33,33)).thenReturn(new byte[33]);
        assertThrows(ResponseStatusException.class,()->service.copy("alice","token",0));
        verify(telegram).downloadPart("test",0,33,33);
        verify(db,never()).updateFirst(any(Query.class),any(org.springframework.data.mongodb.core.query.Update.class),eq(Job.class));
    }
    @Test void confirmationRequiresBothReadBackAndPlaintextHash() {
        stage(true,false);
        var result=mock(com.mongodb.client.result.UpdateResult.class);
        when(db.updateFirst(any(Query.class),any(org.springframework.data.mongodb.core.query.Update.class),eq(Job.class))).thenReturn(result);
        String proof="a".repeat(64);
        assertThrows(ResponseStatusException.class,()->service.verify("alice","token",0,proof));
        var query=ArgumentCaptor.forClass(Query.class);
        verify(db).updateFirst(query.capture(),any(org.springframework.data.mongodb.core.query.Update.class),eq(Job.class));
        var filter=query.getValue().getQueryObject();
        assertEquals(true,filter.get("reads.p0"));
        assertEquals(proof,filter.get("hashes.p0"));
        assertEquals("alice",filter.get("owner"));
        assertEquals("token",filter.get("ticket.token"));
    }
    @Test void cannotUseAnotherOwnersTicket() {
        assertThrows(ResponseStatusException.class,()->service.original("bob","token",0));
        var q=ArgumentCaptor.forClass(Query.class);
        verify(db).findOne(q.capture(),eq(Job.class));
        assertEquals("bob",q.getValue().getQueryObject().get("owner"));
        verifyNoInteractions(telegram);
    }
    @Test void rejectsWrongModeAndInvalidKeyBeforeStaging() {
        assertThrows(ResponseStatusException.class,()->service.begin("alice",new Begin(key,false,List.of(file))));
        assertThrows(ResponseStatusException.class,()->service.begin("alice",new Begin("wrong",true,List.of(file))));
        verify(db,never()).insert(any(Job.class));
    }
}
