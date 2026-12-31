package com.argha.telestore.service;

import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.User;
import com.argha.telestore.service.VaultSharing.*;
import com.argha.telestore.service.AccountSharing.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccountSharingTest {
    final MongoTemplate db=mock(MongoTemplate.class);
    final EncryptedUploads uploads=mock(EncryptedUploads.class);
    final AccountEncryptionService keys=mock(AccountEncryptionService.class);
    final DriveTransactions tx=mock(DriveTransactions.class);
    final EmailService mail=mock(EmailService.class);
    final java.time.Instant now=java.time.Instant.parse("2026-06-01T00:00:00Z");
    final AccountSharing service=new AccountSharing(db,keys,uploads,tx,
            java.time.Clock.fixed(now,java.time.ZoneOffset.UTC),mail,"https://example.org");
    final String file="f".repeat(32),grant="a".repeat(32),email="recipient@example.org";
    final Media media=Media.builder().id(file).userId("alice").encryption(
            new Media.Encryption("key",file,"metadata","owner wrapped key")).build();
    static String box(int n){return Base64.getEncoder().encodeToString(new byte[n]);}

    AccountSharingTest(){
        when(tx.write(any())).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        var result=mock(com.mongodb.client.result.UpdateResult.class);
        when(result.getMatchedCount()).thenReturn(1L);
        when(db.updateFirst(any(Query.class),any(Update.class),eq(Media.class))).thenReturn(result);
        when(db.findOne(any(Query.class),eq(Media.class))).thenReturn(media);
    }
    @Test void emailGrantPinsDirectoryKeyAndExposesOnlyThisRecipient() {
        User person=new User();
        person.setEmail(email);
        person.setId("bob");
        when(db.find(any(Query.class),eq(User.class))).thenReturn(List.of(person));
        var identity=new Identity(box(422),box(1800));
        when(db.findById("bob",AccountSharing.Directory.class)).thenReturn(new AccountSharing.Directory("bob","k",identity));
        var contact=service.lookup("alice",email);
        var request=new Invite(grant,Role.VIEWER,contact,box(384),box(220),null,null);
        var response=service.invite("alice",file,false,new Request("metadata",request,null,true));
        assertEquals(email,response.getFirst().email());
        verify(mail).sendShareEmail(eq(email),contains("/drive/shared"));
        var incorrect=new Invite(grant,Role.VIEWER,new Contact(email,"wrong"),box(384),box(220),null,null);
        assertThrows(ResponseStatusException.class,()->service.invite("alice",file,false,new Request("metadata",incorrect,null,true)));
        media.setEncryptedGrants(List.of(new Media.EncryptedGrant(grant,"bob",email,box(384),box(220),null,null,null,null,null),
                new Media.EncryptedGrant("other","eve","eve@example.org","otherKey","otherBundle",null,null,null,null,null)));
        when(db.find(any(Query.class),eq(Media.class))).thenReturn(List.of(media));
        var inbox=service.inbox("bob");
        assertEquals(1,inbox.size());
        assertEquals(grant,inbox.getFirst().grantId());
        assertFalse(inbox.toString().contains("owner wrapped key"));
        assertFalse(inbox.toString().contains("otherKey"));
        assertEquals(1,service.change("alice",file,false,grant,null).size());
    }
    @Test void rejectsStaleFilesAndExpiredLinks() {
        var invite=new Invite(grant,Role.VIEWER,null,null,box(200),box(32),box(60));
        assertThrows(ResponseStatusException.class,()->service.invite("alice",file,false,new Request("changed",invite,null,true)));
        var edit=new Invite(grant,Role.EDITOR,null,null,box(200),box(32),box(60));
        assertThrows(ResponseStatusException.class,()->service.invite("alice",file,false,new Request("metadata",edit,now,false)));
        verify(db,never()).updateFirst(any(Query.class),any(Update.class),eq(Media.class));
    }
    @Test void linkRequiresMatchingVerifierAndRevocationRemovesAccess() throws Exception {
        String hash=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(new byte[32]));
        var link=new Media.EncryptedGrant(grant,null,null,null,box(200),hash,box(60),null,null,null);
        media.setEncryptedGrants(List.of(link));
        var delivery=service.link(grant,box(32));
        assertNull(delivery.keyBox());
        assertEquals("account/alice/key",delivery.vaultId());
        assertThrows(ResponseStatusException.class,()->service.link(grant,"x"+box(32).substring(1)));
        assertTrue(service.change("alice",file,false,grant,null).isEmpty());
        media.setEncryptedGrants(List.of());
        assertThrows(ResponseStatusException.class,()->service.link(grant,box(32)));
    }
    @Test void eachReadMatchesGrantAndCredentialTogetherOnLiveEncryptedFile() {
        service.download("bob",null,grant,file,3);
        service.download(null,box(32),grant,file,3);
        var q=ArgumentCaptor.forClass(Query.class);
        verify(uploads,times(2)).readPart(q.capture(),eq(3));
        for(Query item:q.getAllValues()){
            var filter=item.getQueryObject();
            assertEquals(file,filter.get("encryption.fileId"));
            assertTrue(filter.containsKey("trashId"));
            assertNull(filter.get("trashId"));
            assertTrue(filter.get("encryptedGrants").toString().contains("$elemMatch"));
            assertTrue(filter.get("encryptedGrants").toString().contains(grant));
        }
        assertTrue(q.getAllValues().getFirst().getQueryObject().toString().contains("bob"));
        assertFalse(q.getValue().getQueryObject().toString().contains(box(32)));
        assertThrows(ResponseStatusException.class,()->service.download(null,null,grant,file,0));
    }

    @Test void expiredLinkDeniedEvenWithCorrectToken() {
        var hash=EncryptedFolderPlan.hash(new byte[32]);
        var link=new Media.EncryptedGrant(grant,null,null,null,box(200),hash,box(60),"EDITOR",now,null);
        media.setEncryptedGrants(List.of(link));
        assertThrows(ResponseStatusException.class,()->service.link(grant,box(32)));
        service.download(null,box(32),grant,file,2);
        var q=ArgumentCaptor.forClass(Query.class);
        verify(uploads).readPart(q.capture(),eq(2));
        var filter=q.getValue().getQueryObject().toString();
        assertTrue(filter.contains("expiresAt") && filter.contains("$gt"));
    }
    @Test void editorMutationRequiresLiveEditorGrantOnSameFile() {
        service.rename("bob",null,grant,file,box(50));
        var q=ArgumentCaptor.forClass(Query.class);
        verify(db).updateFirst(q.capture(),any(Update.class),eq(Media.class));
        var filter=q.getValue().getQueryObject();
        assertEquals(file,filter.get("encryption.fileId"));
        assertTrue(filter.get("encryptedGrants").toString().contains("EDITOR"));
        assertTrue(filter.get("encryptedGrants").toString().contains("bob"));
        assertTrue(filter.get("encryptedGrants").toString().contains("expiresAt"));
    }
    @Test void nestedFolderOnlyDeliversGrantedVersionsStillInTree() {
        var root=new com.argha.telestore.entity.Folder();
        root.setName("Work");root.setId("root");root.setUserId("alice");
        var child=new com.argha.telestore.entity.Folder();
        child.setName("Docs");child.setParentFolderId("root");child.setId("child");
        media.setFolderId("child");media.setSize(4L);
        when(db.find(any(Query.class),eq(com.argha.telestore.entity.Folder.class))).thenReturn(List.of(child));
        when(db.find(any(Query.class),eq(Media.class))).thenReturn(List.of(media));
        var plan=EncryptedFolderPlan.snapshot(db,root,null);
        assertEquals("Docs/",plan.files().getFirst().path());
        var versions=plan.versions();
        assertEquals(1,EncryptedFolderPlan.snapshot(db,root,versions).files().size());
        assertTrue(EncryptedFolderPlan.snapshot(db,root,Map.of()).files().isEmpty());
        when(db.findOne(any(Query.class),eq(com.argha.telestore.entity.Folder.class))).thenReturn(child);
        assertNotNull(EncryptedFolderPlan.member(db,root,versions,file));
        child.setParentFolderId(null);
        assertThrows(ResponseStatusException.class,()->EncryptedFolderPlan.member(db,root,versions,file));
        media.setFolderId("root");
        media.setEncryption(new Media.Encryption("key",file,"new","new-key"));
        assertThrows(ResponseStatusException.class,()->EncryptedFolderPlan.member(db,root,versions,file));
    }
    @Test void notificationFailureKeepsTheCommittedGrant() {
        User person=new User();
        person.setEmail(email);person.setId("bob");
        when(db.find(any(Query.class),eq(User.class))).thenReturn(List.of(person));
        when(db.findById("bob",AccountSharing.Directory.class)).thenReturn(
                new AccountSharing.Directory("bob","k",new Identity(box(422),box(1800))));
        var invite=new Invite(grant,Role.EDITOR,service.lookup("alice",email),box(384),box(220),null,null);
        doThrow(new RuntimeException()).when(mail).sendShareEmail(anyString(),anyString());
        var result=service.invite("alice",file,false,new Request("metadata",invite,null,true));
        assertTrue(result.getFirst().notificationFailed());
        assertEquals(Role.EDITOR,result.getFirst().role());
        var ordered=inOrder(db,mail);
        ordered.verify(db).updateFirst(any(Query.class),any(Update.class),eq(Media.class));
        ordered.verify(mail).sendShareEmail(eq(email),contains("Editor"));
    }
}
