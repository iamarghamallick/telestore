package com.argha.telestore.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.VaultMoves.*;
import com.argha.telestore.service.impl.TelegramServiceImpl;
import com.mongodb.client.result.DeleteResult;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.web.server.ResponseStatusException;

class VaultMovesTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final VaultService vault=mock(VaultService.class);
    final VaultChunks chunks=mock(VaultChunks.class);
    final TelegramServiceImpl telegram=mock(TelegramServiceImpl.class);
    final DriveTransactions transactions=mock(DriveTransactions.class);
    final VaultMoves moves=new VaultMoves(db,transactions,vault,chunks,telegram,Clock.systemUTC());
    final String dest="a".repeat(32),ticket="b".repeat(32),folderId="c".repeat(32);
    final Media original=Media.builder().id("source").userId("alice").filename("photo.jpg").size(4L)
            .folderId("child").media(new TelegramMedia(10L,11L,"file","unique")).build();
    final Selection selection=new Selection(List.of(),List.of("parent"));
    final VaultService.Entry entry=new VaultService.Entry(dest,"wrapped","cipher");
    final Plan plan;

    VaultMovesTest(){
        var parent=new Folder();parent.setId("parent");parent.setName("Travel");
        var child=new Folder();child.setId("child");child.setParentFolderId("parent");child.setName("Day one");
        var empty=new Folder();empty.setId("empty");empty.setParentFolderId("child");empty.setName("Empty");
        when(db.find(any(Query.class),eq(Folder.class))).thenReturn(List.of(parent,child,empty));
        when(db.find(any(Query.class),eq(Media.class))).thenReturn(List.of(original));
        when(vault.settings("alice")).thenReturn(new VaultService.Settings(1,"vault","salt","password","recovery"));
        when(transactions.write(any())).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        plan=moves.plan("alice",selection);
        when(db.findById("alice",Batch.class)).thenReturn(new Batch("alice",ticket,"vault",selection,plan));
    }

    private Commit commit(){
        var labels=plan.folders().stream().map(f->new Label(f.id(), switch(f.id()){
            case "child"->folderId;case "parent"->"d".repeat(32);default->"e".repeat(32);
        },Base64.getEncoder().encodeToString(new byte[40]))).toList();
        return new Commit("vault",ticket,labels);
    }

    private void receipt(Map<String,Boolean> verified) {
        String key="alice:"+ticket+":source";
        when(db.findById(key,Transfer.class)).thenReturn(
                new Transfer(key,"alice",ticket,plan.files().getFirst(),List.of("file"),entry,Map.of(),Map.of(),verified));
    }

    @Test void resumesExistingDestinationAndDistinguishesReceivedFromVerified(){
        receipt(Map.of());
        when(db.findById("alice:"+dest,VaultChunks.Manifest.class)).thenReturn(
                new VaultChunks.Manifest("alice:"+dest,"alice",entry,4,1,Map.of("p0",original.getMedia()),Map.of(),1,false,false));
        var ready=moves.prepare("alice",ticket,"source",new VaultService.Entry("other","key","box"));
        assertEquals(entry,ready.entry());
        assertEquals(List.of(0),ready.received());
        assertTrue(ready.verified().isEmpty());
        verifyNoInteractions(telegram,chunks);
    }

    @Test void readsOnlyFinalDocumentAboveTwentyMegabytes(){
        String key="alice:"+ticket+":source";
        long size=6L*VaultChunks.CHUNK+3;
        original.setSize(size);
        original.setAdditionalParts(List.of(new TelegramMedia(10L,17L,"last","final")));
        var source=new Source("source","child","photo.jpg","image/jpeg",size,"revision");
        when(db.findOne(any(Query.class),eq(Transfer.class))).thenReturn(
                new Transfer(key,"alice",ticket,source,List.of("last"),entry,Map.of(),Map.of(),Map.of()));
        when(db.findOne(any(Query.class),eq(Media.class))).thenReturn(original);
        var remote=mock(com.argha.telestore.dto.telegram.TelegramFile.class);
        when(remote.getFilePath()).thenReturn("path");
        when(telegram.getFile("last")).thenReturn(remote);
        when(telegram.downloadPart("path",0,3,3)).thenReturn(new byte[]{1,2,3});
        when(db.updateFirst(any(Query.class),any(org.springframework.data.mongodb.core.query.Update.class),eq(Transfer.class)))
                .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1,1L,null));
        assertArrayEquals(new byte[]{1,2,3},moves.original("alice",ticket,"source",6));
        verify(telegram,never()).downloadFile(anyString());
        verify(telegram,never()).getFile("file");
    }

    @Test void refusesProofWithoutMatchingSourceHashAndReadReceipt(){
        when(db.updateFirst(any(Query.class),any(org.springframework.data.mongodb.core.query.Update.class),eq(Transfer.class)))
                .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(0,0L,null));
        assertThrows(ResponseStatusException.class,()->moves.verify("alice",ticket,"source",0,new Digest("a".repeat(64))));
        verify(db).updateFirst(argThat((Query q)-> q.getQueryObject().getBoolean("reads.p0")
                && "a".repeat(64).equals(q.getQueryObject().getString("hashes.p0"))),
                any(org.springframework.data.mongodb.core.query.Update.class),eq(Transfer.class));
        verifyNoInteractions(telegram);
    }

    @Test void driveUploadsAreSplitAndDownloadInOrder() throws Exception {
        var service=new com.argha.telestore.service.impl.MediaServiceImpl(null,db,telegram,null,null,transactions);
        byte[] bytes=new byte[5*VaultChunks.CHUNK+5];
        bytes[bytes.length-1]=42;
        var payload=new org.springframework.mock.web.MockMultipartFile("file","big.mp4","video/mp4",bytes);
        var parts=new HashMap<String,byte[]>();
        when(telegram.uploadBytes(eq("drive.bin"),any(byte[].class))).thenAnswer(invocation->{
            String id="part"+parts.size();
            parts.put(id,invocation.getArgument(1));
            return new TelegramMedia(1L,(long)parts.size(),id,"unique");
        });
        var media=service.prepareUpload("alice",payload,null);
        assertEquals(6,media.documents().count());
        assertEquals(5,parts.get("part5").length);
        when(telegram.getFile(anyString())).thenAnswer(invocation->{
            var remote=mock(com.argha.telestore.dto.telegram.TelegramFile.class);
            String id=invocation.getArgument(0);
            when(remote.getFilePath()).thenReturn(id);
            return remote;
        });
        when(telegram.downloadFile(anyString())).thenAnswer(i->parts.get(i.getArgument(0)));
        var out=new java.io.ByteArrayOutputStream();
        service.writeContent(media,out);
        assertArrayEquals(bytes,out.toByteArray());
    }

    @Test void legacyRangeHandlesGatewaysIgnoringRangeAndRejectsShortReads(){
        var builder=org.springframework.web.client.RestClient.builder().baseUrl("https://files.test");
        var server=org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
        var client=builder.build();
        var service=new TelegramServiceImpl(client,client,"10");
        var match=org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://files.test/path");
        server.expect(match).andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header("Range","bytes=2-4"))
            .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                    new byte[]{1,2,3,4,5},org.springframework.http.MediaType.APPLICATION_OCTET_STREAM));
        server.expect(match).andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                    new byte[]{1,2,3},org.springframework.http.MediaType.APPLICATION_OCTET_STREAM));
        assertArrayEquals(new byte[]{3,4,5},service.downloadPart("path",2,3,5));
        assertThrows(ResponseStatusException.class,()->service.downloadPart("path",2,3,5));
        server.verify();
    }

    @Test void missingFolderOrChangedTreeCannotBeRemoved(){
        assertEquals(3,plan.folders().size());
        assertThrows(ResponseStatusException.class,()->moves.plan("alice",new Selection(List.of(),List.of("foreign"))));
        original.setFilename("changed");
        assertThrows(ResponseStatusException.class,()->moves.commit("alice",commit()));
        verify(db,never()).remove(any(Query.class),any(Class.class));
        verifyNoInteractions(telegram);
    }

    @Test void requiresReadBackAndMatchingDigest(){
        receipt(Map.of());
        assertThrows(ResponseStatusException.class,()->moves.commit("alice",commit()));
        receipt(Map.of("p1",true));
        assertThrows(ResponseStatusException.class,()->moves.commit("alice",commit()));
        verify(db,never()).remove(any(Query.class),any(Class.class));
        verifyNoInteractions(telegram);
    }

    @Test void verifiedTreeKeepsNestedAndEmptyDirectoriesAndDefersDeletion(){
        receipt(Map.of("p0",true));
        when(chunks.finishMove("alice",dest,ticket)).thenReturn(entry);
        when(db.findById("alice:"+dest,VaultChunks.Manifest.class)).thenReturn(
            new VaultChunks.Manifest("alice:"+dest,"alice",entry,4,1,Map.of(),Map.of(),1,true,true));
        when(db.findById("alice:"+dest,VaultService.Stored.class)).thenReturn(
            new VaultService.Stored("alice:"+dest,"alice",entry,null));
        Map<String,Directory> directories=new HashMap<>();
        when(db.insert(any(Directory.class))).thenAnswer(i->{Directory d=i.getArgument(0);directories.put(d.id(),d);return d;});
        when(db.findById(anyString(),eq(Directory.class))).thenAnswer(i->directories.get(i.getArgument(0)));
        when(db.remove(any(Query.class),eq(Media.class))).thenReturn(DeleteResult.acknowledged(1));
        when(db.remove(any(Query.class),eq(Folder.class))).thenReturn(DeleteResult.acknowledged(3));
        assertEquals(1,moves.commit("alice",commit()).size());
        assertEquals(List.of(dest),directories.get("alice:"+folderId).folder().files());
        assertEquals(folderId,directories.get("alice:"+"e".repeat(32)).folder().parent());
        verify(db).insert(anyList(),eq(Cleanup.class));
        verifyNoInteractions(telegram);
    }

    @Test void deletionFailureRetainsRetryRecord(){
        when(db.findOne(any(Query.class),eq(Cleanup.class))).thenReturn(new Cleanup("job","alice",10L,11L));
        when(telegram.deleteOriginal(10L,11L)).thenReturn(false,true);
        assertFalse(moves.cleanup("alice","job"));
        verify(db,never()).remove(any(Query.class),eq(Cleanup.class));
        assertTrue(moves.cleanup("alice","job"));
        verify(db).remove(any(Query.class),eq(Cleanup.class));
    }
}
