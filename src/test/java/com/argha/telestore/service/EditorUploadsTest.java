package com.argha.telestore.service;

import com.argha.telestore.entity.*;
import com.argha.telestore.service.EditorUploads.*;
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

class EditorUploadsTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final EncryptedUploads uploads=mock(EncryptedUploads.class);
    final AccountSharing sharing=mock(AccountSharing.class);
    final DriveTransactions tx=mock(DriveTransactions.class);
    final DriveConversions conversions=mock(DriveConversions.class);
    final Clock clock=Clock.fixed(Instant.parse("2026-01-10T00:00:00Z"),ZoneOffset.UTC);
    final EditorUploads service=new EditorUploads(db,sharing,tx,uploads,mock(TelegramService.class),conversions,clock);
    final String file="b".repeat(32),grant="a".repeat(32);
    final Access actor=new Access("bob",grant,null);
    final Folder root=new Folder();
    final String box=Base64.getEncoder().encodeToString(new byte[60]);
    final Start start=new Start(file,box,10,null,box);

    EditorUploadsTest(){
        when(tx.write(any())).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        root.setName("Example");
        root.setId("root");
        root.setUserId("alice");
        root.setEncryptedChannel(box);
        when(tx.touchParent("alice","root")).thenReturn(true);
        when(sharing.editor("bob",null,grant,file,null)).thenReturn(new AccountSharing.Editor("alice",root,null,"key"));
    }

    void stage(Start request,boolean verified) {
        var pointer=mock(TelegramMedia.class);
        var job=new Job("stage","bob",grant,"alice","root",request,clock.instant().plusSeconds(60),
                verified?Map.of("p0",true):Map.of());
        when(db.findById("stage",Job.class)).thenReturn(job);
        when(db.findById(job.upload(),EncryptedUploads.Upload.class)).thenReturn(new EncryptedUploads.Upload(
                job.upload(),job.namespace(),new EncryptedUploads.Start("key","root",null,10),
                Map.of("p0",pointer),Map.of()));
    }
    @Test void additionsBelongToOwnerAndRequireReadBack() {
        stage(start,false);
        assertThrows(ResponseStatusException.class,()->service.finish(actor,"stage"));
        verify(db,never()).insert(any(Media.class));
        stage(start,true);
        service.finish(actor,"stage");
        var saved=ArgumentCaptor.forClass(Media.class);
        verify(db).insert(saved.capture());
        assertEquals("alice",saved.getValue().getUserId());
        assertEquals("root",saved.getValue().getFolderId());
        assertEquals("live.root."+box+"."+box,saved.getValue().getEncryption().wrappedKey());
        assertEquals(box,saved.getValue().getEncryptedFolderKeys().get("root"));
    }
    @Test void revocationAndWrongActorBlockCommit() {
        stage(start,true);
        assertThrows(ResponseStatusException.class,()->service.finish(new Access("eve",grant,null),"stage"));
        when(sharing.editor("bob",null,grant,file,null)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN));
        assertThrows(ResponseStatusException.class,()->service.finish(actor,"stage"));
        verify(db,never()).insert(any(Media.class));
    }
    @Test void replacementKeepsOwnerKeyAndArchivesOldParts() {
        var prior=mock(TelegramMedia.class);
        var m=Media.builder().userId("alice").id(file).size(10L).additionalParts(List.of(prior))
                .encryption(new Media.Encryption("key",file,"old","owner-key")).build();
        when(sharing.editor("bob",null,grant,file,"old")).thenReturn(new AccountSharing.Editor("alice",root,m,"key"));
        stage(new Start(file,box,10,"old",null),true);
        service.finish(actor,"stage");
        verify(db).save(m);
        assertEquals("owner-key",m.getEncryption().wrappedKey());
        assertEquals(box,m.getEncryption().metadata());
        var history=ArgumentCaptor.forClass(EncryptedHistory.Version.class);
        verify(db).insert(history.capture());
        assertEquals("old",history.getValue().metadata());
        assertEquals(List.of(prior),history.getValue().parts());
        verifyNoInteractions(conversions);
    }
    @Test void viewersExpiredGrantsAndStaleVersionsAreDenied() {
        var acl=new AccountSharing(db,mock(AccountEncryptionService.class),uploads,tx,clock,mock(EmailService.class),"");
        var m=Media.builder().userId("alice").id(file).encryption(new Media.Encryption("key",file,"new","owner-key")).build();
        when(db.findOne(any(Query.class),eq(Media.class))).thenReturn(m);
        for(String role:List.of("VIEWER","EDITOR")) {
            m.setEncryptedGrants(List.of(new Media.EncryptedGrant(grant,"bob","email",box,box,null,null,role,null,null)));
            assertThrows(ResponseStatusException.class,()->acl.editor("bob",null,grant,file,"old"));
            if(role.equals("VIEWER"))assertThrows(ResponseStatusException.class,()->acl.editor("bob",null,grant,file,"new"));
            else assertSame(m,acl.editor("bob",null,grant,file,"new").media());
        }
        m.setEncryptedGrants(List.of(new Media.EncryptedGrant(grant,"bob","email",box,box,null,null,"EDITOR",clock.instant(),null)));
        assertThrows(ResponseStatusException.class,()->acl.editor("bob",null,grant,file,"new"));
    }

    @Test void onlyLiveGrantsSeeAdditionsAndMembershipRequiresContainment() {
        var m=Media.builder().id(file).folderId("root").userId("alice").size(10L)
                .encryption(new Media.Encryption("key",file,box,"owner")).build();
        var live=Map.of("live","key");
        when(db.find(any(Query.class),eq(Media.class))).thenReturn(List.of(m));
        when(db.findOne(any(Query.class),eq(Media.class))).thenReturn(m);
        assertTrue(EncryptedFolderPlan.snapshot(db,root,live).files().isEmpty());
        m.setEncryptedFolderKeys(Map.of("root",box));
        assertEquals(1,EncryptedFolderPlan.snapshot(db,root,live).files().size());
        assertTrue(EncryptedFolderPlan.snapshot(db,root,Map.of()).files().isEmpty());
        assertNotNull(EncryptedFolderPlan.member(db,root,live,file));
        m.setFolderId(null);
        assertThrows(ResponseStatusException.class,()->EncryptedFolderPlan.member(db,root,live,file));
    }
}
