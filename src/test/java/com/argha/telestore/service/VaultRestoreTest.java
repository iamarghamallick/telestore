package com.argha.telestore.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.VaultRestore.*;
import com.argha.telestore.service.impl.TelegramServiceImpl;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.mock.web.MockMultipartFile;

class VaultRestoreTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final VaultService vault=mock(VaultService.class);
    final VaultMoves moves=mock(VaultMoves.class);
    final TelegramServiceImpl telegram=mock(TelegramServiceImpl.class);
    final DriveTransactions transactions=mock(DriveTransactions.class);
    final VaultRestore service=new VaultRestore(db,transactions,vault,telegram,Clock.systemUTC(),moves);
    final String file="a".repeat(32),batch="b".repeat(32),root="c".repeat(32);
    final VaultService.Entry entry=new VaultService.Entry(file,"wrapped","box");
    final TelegramMedia encrypted=new TelegramMedia(10L,1L,"encrypted","one");
    final TelegramMedia plain=new TelegramMedia(10L,2L,"plain","two");
    final VaultService.Stored stored=new VaultService.Stored("alice:"+file,"alice",entry,encrypted);
    final Map<String,Folder> directories=new HashMap<>();
    final Map<String,Media> published=new HashMap<>();

    VaultRestoreTest() {
        when(vault.settings("alice")).thenReturn(new VaultService.Settings(1,"vault","salt","password","recovery"));
        when(transactions.write(any())).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        when(db.findById(stored.id(),VaultService.Stored.class)).thenReturn(stored);
        when(db.insert(any(Folder.class))).thenAnswer(i->{Folder f=i.getArgument(0);directories.put(f.getId(),f);return f;});
        when(db.findById(anyString(),eq(Folder.class))).thenAnswer(i->directories.get(i.getArgument(0)));
        when(db.insert(any(Media.class))).thenAnswer(i->{Media m=i.getArgument(0);published.put(m.getId(),m);return m;});
        when(db.findById(anyString(),eq(Media.class))).thenAnswer(i->published.get(i.getArgument(0)));
    }

    private Commit request(String digest){
        return new Commit("vault",batch,null,List.of(),List.of(
                new Copy(entry,"audio.mp3","audio/mpeg",3,List.of(digest))));
    }
    private Stage stage(String hash){
        return new Stage("part","alice",batch,entry,plain,hash,3,Instant.now().plusSeconds(600));
    }

    @Test void rejectsUnverifiedOrMismatchedCopies(){
        when(db.findAndRemove(any(Query.class),eq(Stage.class))).thenReturn(stage(null),stage("wrong"));
        assertThrows(ResponseStatusException.class,()->service.commit("alice",request("digest")));
        assertThrows(ResponseStatusException.class,()->service.commit("alice",request("digest")));
        assertTrue(published.isEmpty());
        verify(db,never()).remove(stored);
        verifyNoInteractions(telegram,moves);
    }
    @Test void verifiesTelegramBytesBeforeRecordingDigest() throws Exception {
        var upload=new MockMultipartFile("file","drive.bin","application/octet-stream",new byte[]{1,2,3});
        when(vault.download("alice",file)).thenReturn(new byte[31]);
        when(telegram.uploadDocument(upload)).thenReturn(plain);
        var remote=mock(com.argha.telestore.dto.telegram.TelegramFile.class);
        when(telegram.getFile("plain")).thenReturn(remote);
        when(remote.getFilePath()).thenReturn("path");
        when(telegram.downloadFile("path")).thenReturn(new byte[]{1,2,4});
        assertThrows(ResponseStatusException.class,()->service.stage("alice",batch,file,0,upload));
        verify(db,never()).remove(stored);
        verify(telegram,never()).deleteOriginal(anyLong(),anyLong());
        verifyNoInteractions(moves);
    }
    @Test void publishesLegacyCopyAndOnlyQueuesEncryptedPointer(){
        when(db.findAndRemove(any(Query.class),eq(Stage.class))).thenReturn(stage("digest"));
        var ids=service.commit("alice",request("digest"));
        assertEquals(1,ids.size());
        var result=published.values().iterator().next();
        assertEquals("mp3",result.getExtension());
        assertEquals(plain,result.getMedia());
        verify(db).insert(new VaultMoves.Cleanup(ids.getFirst(),"alice",10L,1L));
        verify(db).remove(stored);
        verifyNoInteractions(moves,telegram);
    }
    @Test void staleFolderCannotDiscardUnreviewedItems(){
        var folder=new VaultMoves.VaultFolder(root,null,"box",List.of(file,"new"));
        when(db.find(any(Query.class),eq(VaultMoves.Directory.class))).thenReturn(
                List.of(new VaultMoves.Directory("alice:"+root,"alice",folder)));
        var request=new Commit("vault",batch,root,List.of(new Label(root,"box","Photos")),request("hash").files());
        assertThrows(ResponseStatusException.class,()->service.commit("alice",request));
        verify(db,never()).remove(stored);
        verifyNoInteractions(moves,telegram);
    }
    @Test void chunkedFolderRestoresInOrderAndQueuesEveryEncryptedPart(){
        var source=new VaultService.Stored(stored.id(),"alice",entry,null);
        when(db.findById(stored.id(),VaultService.Stored.class)).thenReturn(source);
        var second=new TelegramMedia(10L,3L,"encrypted2","three");
        var dest=new TelegramMedia(10L,4L,"part2","four");
        long size=VaultChunks.CHUNK+1;
        var manifest=new VaultChunks.Manifest(stored.id(),"alice",entry,size,2,Map.of("p0",encrypted,"p1",second),Map.of(),2,true,true);
        when(db.findById(stored.id(),VaultChunks.Manifest.class)).thenReturn(manifest);
        var folder=new VaultMoves.VaultFolder(root,null,"box",List.of(file));
        when(db.find(any(Query.class),eq(VaultMoves.Directory.class))).thenReturn(
                List.of(new VaultMoves.Directory("alice:"+root,"alice",folder)));
        Instant future=Instant.now().plusSeconds(600);
        when(db.findAndRemove(any(Query.class),eq(Stage.class))).thenReturn(
            new Stage("first","alice",batch,entry,plain,"first",VaultChunks.CHUNK,future),
            new Stage("second","alice",batch,entry,dest,"second",1,future));
        var request=new Commit("vault",batch,root,List.of(new Label(root,"box","Videos")),
            List.of(new Copy(entry,"video.mp4","video/mp4",size,List.of("first","second"))));
        assertEquals(2,service.commit("alice",request).size());
        Media result=published.values().iterator().next();
        assertNotNull(result.getFolderId());
        assertEquals(List.of(plain,dest),result.documents().toList());
        verify(db).remove(manifest);
        verify(db).remove(source);
        verifyNoInteractions(moves,telegram);
    }
}
