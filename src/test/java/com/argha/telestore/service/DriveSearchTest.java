package com.argha.telestore.service;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.service.DriveSearch.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DriveSearchTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final DriveSearch service=new DriveSearch(db);

    @Test void scopedMetadataPagesExcludeTrashAndTelegramPointers() {
        when(db.find(any(Query.class),eq(Media.class))).thenReturn(Collections.nCopies(101,Media.builder().build()));
        var result=service.search("alice",new Filter(Kind.ALL,Storage.ALL,null,null,null,null,null,100));
        assertEquals(100,result.files().size());
        assertEquals(200L,result.next());
        var queries=ArgumentCaptor.forClass(Query.class);
        verify(db).find(queries.capture(),eq(Media.class));
        verify(db).find(queries.capture(),eq(Folder.class));
        for(var q:queries.getAllValues()){
            assertEquals("alice",q.getQueryObject().get("userId"));
            assertTrue(q.getQueryObject().containsKey("trashId"));
            assertEquals(100,q.getSkip());
            assertFalse(q.getFieldsObject().containsKey("media"));
            assertFalse(q.getFieldsObject().containsKey("additionalParts"));
        }
    }
    @Test void filtersEncryptedFilesBySizeAndLocalDayBoundsWithoutNeedingNames(){
        var start=Instant.parse("2026-05-01T18:30:00Z");
        service.search("alice",new Filter(Kind.ALL,Storage.ENCRYPTED,null,start,start.plusSeconds(86400),0L,25L,0));
        var q=ArgumentCaptor.forClass(Query.class);
        verify(db).find(q.capture(),eq(Media.class));
        verify(db,never()).find(any(Query.class),eq(Folder.class));
        var filter=q.getValue().getQueryObject();
        assertTrue(filter.containsKey("encryption"));
        assertTrue(filter.containsKey("$or"));
        assertEquals(Map.of("$gte",0L,"$lte",25L),filter.get("size"));
        assertFalse(filter.containsKey("filename"));
    }
    @Test void onlyStandardNamesCanBeSubmittedAndRegexIsLiteral(){
        assertThrows(ResponseStatusException.class,()->service.search("a",
                new Filter(Kind.FILE,Storage.ALL,"private",null,null,null,null,0)));
        assertThrows(ResponseStatusException.class,()->service.search("a",
                new Filter(Kind.FILE,Storage.ALL,null,null,null,3L,1L,0)));
        service.search("a",new Filter(Kind.FOLDER,Storage.STANDARD,"a.*",null,null,null,null,0));
        var q=ArgumentCaptor.forClass(Query.class);
        verify(db).find(q.capture(),eq(Folder.class));
        var pattern=(java.util.regex.Pattern)q.getValue().getQueryObject().get("name");
        assertTrue(pattern.matcher("A.*").find());
        assertFalse(pattern.matcher("apple").find());
        verify(db,never()).find(any(Query.class),eq(Media.class));
    }
}
