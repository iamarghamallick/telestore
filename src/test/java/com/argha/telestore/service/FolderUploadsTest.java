package com.argha.telestore.service;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.service.FolderUploads.*;
import com.argha.telestore.service.impl.MediaServiceImpl;
import com.argha.telestore.service.impl.TelegramServiceImpl;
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

class FolderUploadsTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final DriveTransactions tx=mock(DriveTransactions.class);
    final FolderUploads uploads=new FolderUploads(db,tx,Clock.systemUTC());
    final String batch="a".repeat(32);
    final Tree tree=new Tree(batch,"work",List.of(new Node("Photos",-1),new Node("2026",0),
            new Node("Empty",1),new Node("Photos",-1),new Node("2026",3)));
    FolderUploadsTest() {
        when(tx.write(any())).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        when(tx.touchParent("alice","work")).thenReturn(true);
    }
    @Test void createsSeparateRootsAndPreservesAllLevelsIncludingEmptyFolders() {
        var existing=new Folder();
        existing.setName("Photos");
        when(db.find(any(Query.class),eq(Folder.class))).thenReturn(List.of(existing));
        var folders=uploads.create("alice",tree);
        assertEquals(5,folders.size());
        assertEquals("Photos (2)",folders.get(0).getName());
        assertEquals("Photos (3)",folders.get(3).getName());
        assertEquals("work",folders.get(0).getParentFolderId());
        assertEquals(folders.get(0).getId(),folders.get(1).getParentFolderId());
        assertEquals(folders.get(1).getId(),folders.get(2).getParentFolderId());
        assertEquals(folders.get(3).getId(),folders.get(4).getParentFolderId());
        assertTrue(folders.stream().allMatch(f->"alice".equals(f.getUserId())));
        verify(db).insert(folders,Folder.class);
    }
    @Test void validatesEntireTreeBeforeWritingAndRejectsOtherOwnersDestinations() {
        for(var node:List.of(new Node("..",0),new Node("a/b",0),new Node("a\\b",0),
                new Node("loop",1),new Node("bad",-2),new Node(" ",0))) {
            assertThrows(ResponseStatusException.class,()->uploads.create("alice",
                    new Tree(batch,"work",List.of(new Node("valid",-1),node))));
        }
        assertThrows(ResponseStatusException.class,()->uploads.create("bob",tree));
        verifyNoInteractions(db);
    }
    @Test void retryUsesOriginalFolderIdsAndRejectsMovedDestinations() {
        var folders=uploads.create("alice",tree);
        var receipt=ArgumentCaptor.forClass(Receipt.class);
        verify(db).insert(receipt.capture());
        when(db.findById("alice:"+batch,Receipt.class)).thenReturn(receipt.getValue());
        when(db.find(any(Query.class),eq(Folder.class))).thenReturn(folders.reversed());
        assertEquals(folders,uploads.create("alice",tree));
        folders.get(1).setParentFolderId("elsewhere");
        assertThrows(ResponseStatusException.class,()->uploads.create("alice",tree));
        verify(db,times(1)).insert(anyList(),eq(Folder.class));
    }
    @Test void zeroByteStandardFilesDoNotNeedTelegramPointers() throws Exception {
        var telegram=mock(TelegramServiceImpl.class);
        var service=new MediaServiceImpl(null,db,telegram,null,null,tx);
        var media=service.prepareUpload("alice",new MockMultipartFile("file","empty.txt","text/plain",new byte[0]),"work");
        assertEquals(0L,media.getSize());
        assertEquals("work",media.getFolderId());
        assertTrue(media.documents().findAny().isEmpty());
        service.writeContent(media,java.io.OutputStream.nullOutputStream());
        verifyNoInteractions(telegram);
    }
}
