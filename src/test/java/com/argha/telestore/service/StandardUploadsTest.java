package com.argha.telestore.service;

import com.argha.telestore.entity.*;
import com.argha.telestore.service.StandardUploads.*;
import com.argha.telestore.service.impl.TelegramServiceImpl;
import java.time.Clock;
import java.time.Instant;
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

class StandardUploadsTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final DriveTransactions tx=mock(DriveTransactions.class);
    final TelegramServiceImpl telegram=mock(TelegramServiceImpl.class);
    final StandardUploads service=new StandardUploads(db,telegram,tx,Clock.systemUTC());
    final String id="b".repeat(32);
    final int chunk=StandardUploads.CHUNK;
    final Part first=part(1),last=part(2);
    final Start request=new Start(id,"clip.mp4","video/mp4",chunk+1,"folder",fingerprint());
    final Job job=new Job("alice:"+id,"alice",request,Map.of("p1",last,"p0",first),Map.of(),Instant.now());
    private Part part(int n) {
        return new Part(new TelegramMedia(1L,(long)n,"file"+n,"unique"+n),
                StandardUploads.sha256().digest(new byte[]{(byte)n}));
    }
    private String fingerprint() {
        var digest=StandardUploads.sha256();
        digest.update(first.digest());
        digest.update(last.digest());
        return HexFormat.of().formatHex(digest.digest());
    }
    StandardUploadsTest(){
        when(tx.write(any())).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        when(db.findOne(any(Query.class),eq(Job.class))).thenReturn(job);
        when(tx.touchParent("alice","folder")).thenReturn(true);
    }
    @Test void limitsAndPartialTail(){
        StandardUploads.validate(request);
        assertEquals(1,StandardUploads.length(request.size(),1));
        assertEquals(chunk,StandardUploads.length(StandardUploads.MAX,16383));
        assertThrows(ResponseStatusException.class,()->StandardUploads.length(request.size(),2));
        assertThrows(ResponseStatusException.class,()->StandardUploads.validate(
                new Start(id,"huge","video/mp4",StandardUploads.MAX+1,null,fingerprint())));
    }
    @Test void parallelCompletionUsesDriveLayoutInSourceOrder(){
        service.finish("alice",id);
        var saved=ArgumentCaptor.forClass(Media.class);
        verify(db).insert(saved.capture());
        var m=saved.getValue();
        assertEquals(List.of(first.pointer(),last.pointer()),m.documents().toList());
        assertEquals("clip.mp4",m.getFilename());
        assertEquals("mp4",m.getExtension());
        assertEquals("folder",m.getFolderId());
        assertEquals(MediaType.VIDEO,m.getMediaType());
        assertNull(m.getEncryption());
        verify(db).remove(job);
    }
    @Test void missingMismatchedOrTrashedDestinationCannotCommit(){
        for(var parts:List.of(Map.of("p0",first),Map.of("p0",last,"p1",first))){
            var invalid=new Job(job.id(),"alice",request,parts,Map.of(),Instant.now());
            assertThrows(ResponseStatusException.class,()->StandardUploads.ordered(invalid));
        }
        when(tx.touchParent("alice","folder")).thenReturn(false);
        assertThrows(ResponseStatusException.class,()->service.finish("alice",id));
        verify(db,never()).insert(any(Media.class));
        verify(db,never()).remove(job);
    }
    @Test void resumeAndDuplicatePartNeverSendAgain() throws Exception {
        assertEquals(List.of(0,1),service.start("alice",request).received());
        service.part("alice",id,1,new MockMultipartFile("file",new byte[]{2}));
        assertThrows(ResponseStatusException.class,()->service.part("alice",id,1,new MockMultipartFile("file",new byte[]{3})));
        verifyNoInteractions(telegram);
    }
    @Test void cancellationIsScopedAndMissingSessionIsSafe(){
        service.cancel("bob",id);
        var match=ArgumentCaptor.forClass(Query.class);
        verify(db).findAndRemove(match.capture(),eq(Job.class));
        assertEquals("bob",match.getValue().getQueryObject().get("owner"));
        assertEquals("bob:"+id,match.getValue().getQueryObject().get("_id"));
        verifyNoInteractions(telegram);
    }
    @Test void lostFinishResponseIsIdempotent(){
        when(db.findOne(any(Query.class),eq(Job.class))).thenReturn(null);
        when(db.exists(any(Query.class),eq(Media.class))).thenReturn(true);
        assertTrue(service.start("alice",request).complete());
        service.finish("alice",id);
        verify(db,never()).insert(any(Media.class));
    }
}
