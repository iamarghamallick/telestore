package com.argha.telestore.service;

import com.argha.telestore.service.VaultSharing.*;
import com.mongodb.client.result.UpdateResult;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VaultSharingTest {
    private final MongoTemplate db=mock(MongoTemplate.class);
    private final VaultService vault=mock(VaultService.class);
    private final VaultSharing service=new VaultSharing(db,vault);
    private final String file="a".repeat(32), grant="b".repeat(32);
    private static String encoded(int size){return Base64.getEncoder().encodeToString(new byte[size]);}
    private Target target(Role role,String recipient) {
        var g=new Grant(grant,role,recipient,null,null,encoded(50),null,null);
        return new Target("alice:"+file,"alice",file,null,List.of(file),List.of(g),Map.of(),"rev1");
    }

    @Test void ownerAndMembershipAreRequired() {
        assertThrows(ResponseStatusException.class,()->service.create("alice",new Create(file,null,List.of(file))));
        assertThrows(ResponseStatusException.class,()->service.permission("mallory",file,grant,Role.EDITOR));
        assertThrows(ResponseStatusException.class,()->service.download("mallory",null,grant,file));
        assertThrows(ResponseStatusException.class,()->service.download(null,"bad",grant,file));
        verifyNoInteractions(vault);
    }
    @Test void viewerCanOnlyReadGrantedFiles(){
        when(db.findOne(any(Query.class),eq(Target.class))).thenReturn(target(Role.VIEWER,"bob"));
        service.download("bob",null,grant,file);
        verify(vault).download("alice",file);
        assertThrows(ResponseStatusException.class,()->service.download("bob",null,grant,grant));
        assertThrows(ResponseStatusException.class,()->service.download("mallory",null,grant,file));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->
                service.rename("bob",null,grant,file,encoded(32))).getStatusCode().value());
        verifyNoMoreInteractions(vault);
    }
    @Test void linkRequiresHashedTokenOnSameGrantAndNeverReturnsMasterEnvelope(){
        assertThrows(ResponseStatusException.class,()->service.link(encoded(32),grant));
        verify(db).findOne(argThat((Query q)->{
            var elem=q.getQueryObject().get("grants",org.bson.Document.class)
                    .get("$elemMatch",org.bson.Document.class);
            return grant.equals(elem.get("grantId")) && elem.containsKey("recipient") &&
                    elem.get("recipient")==null && "Zmh6rfhivXdsj8GLjp+OIAiXFIVu4jOzkCpZHQ1fKSU=".equals(elem.get("tokenHash"));
        }),eq(Target.class));
    }
    @Test void revokedEditorCannotRestoreAccessBySavingStaleRename(){
        when(db.findOne(any(Query.class),eq(Target.class))).thenReturn(target(Role.EDITOR,"bob"));
        when(db.updateFirst(any(Query.class),any(Update.class),eq(Target.class)))
                .thenReturn(UpdateResult.acknowledged(0L,0L,null));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->
                service.rename("bob",null,grant,file,encoded(32))).getStatusCode().value());
        verify(db).updateFirst(argThat((Query q)->"rev1".equals(q.getQueryObject().get("revision"))),
                argThat((Update u)->u.modifies("aliases."+file)),eq(Target.class));
    }

    @Test void ownerCanRevokeWithoutDeletingOriginal(){
        when(db.findById("alice:"+file,Target.class)).thenReturn(target(Role.EDITOR,"bob"));
        when(db.updateFirst(any(Query.class),any(Update.class),eq(Target.class)))
                .thenReturn(UpdateResult.acknowledged(1L,1L,null));
        service.permission("alice",file,grant,null);
        verify(db).updateFirst(any(Query.class),argThat((Update u)->
            List.of().equals(u.getUpdateObject().get("$set",org.bson.Document.class).get("grants"))),eq(Target.class));
        verifyNoInteractions(vault);
    }
    @Test void publicResponseHidesOwnerAccountAndOwnerKey() {
        var share=target(Role.VIEWER,null);
        when(db.findOne(any(Query.class),eq(Target.class))).thenReturn(share);
        when(vault.settings("alice")).thenReturn(new VaultService.Settings(1,file,"salt","secret","recovery"));
        var entry=new VaultService.Entry(file,"private-key-envelope","encrypted-metadata");
        when(db.find(any(Query.class),eq(VaultService.Stored.class)))
                .thenReturn(List.of(new VaultService.Stored("alice:"+file,"alice",entry,null)));
        var result=service.link(encoded(32),grant);
        assertEquals("a private vault",result.owner());
        assertEquals("encrypted-metadata",result.items().getFirst().metadata());
        assertFalse(result.toString().contains("private-key-envelope"));
        verify(db,never()).findById(anyString(),eq(com.argha.telestore.entity.User.class));
    }
}
