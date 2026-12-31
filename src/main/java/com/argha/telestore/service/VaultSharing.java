package com.argha.telestore.service;

import com.argha.telestore.entity.User;
import com.argha.telestore.service.VaultService.Stored;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class VaultSharing {
    private final MongoTemplate db;
    private final VaultService vault;

    public VaultSharing(MongoTemplate db, VaultService vault) {
        this.db = db;
        this.vault = vault;
    }

    public enum Role { VIEWER, EDITOR }
    public record Identity(String publicKey, String privateBox) {}
    @Document("vault_identities")
    record Directory(@Id String account, Identity identity) {}
    public record Contact(String email, String publicKey) {}
    public record Create(String targetId, String titleBox, List<String> files) {}
    public record Invite(String grantId, Role role, Contact contact, String keyBox, String bundle,
                         String tokenHash, String ownerBox) {}
    record Grant(String grantId, Role role, String recipient, String email, String keyBox, String bundle,
                 String tokenHash, String ownerBox) {}
    @Document("vault_shares")
    record Target(@Id String id, String owner, String targetId, String titleBox, List<String> files,
                  List<Grant> grants, Map<String,String> aliases, String revision) {}
    public record Permission(String grantId, Role role, String email, String ownerBox) {}
    public record Access(String targetId, String titleBox, List<String> files, List<Permission> permissions,
                         Map<String,String> aliases) {}
    public record Item(String fileId, String metadata, String alias) {}
    public record Delivery(String owner, String vaultId, String targetId, String grantId, Role role,
                           String keyBox, String bundle, List<Item> items) {}
    private record Allowed(Target target, Grant grant) {}

    public Identity identity(String user) {
        var item = db.findById(user, Directory.class);
        return item == null ? null : item.identity();
    }

    public void publish(String user, Identity identity) {
        check(vault.settings(user) != null);
        encoded(identity.publicKey(), 422, 422);
        encoded(identity.privateBox(), 1500, 2400);
        // Insert only. A second device must load the original private key, never overwrite it.
        db.insert(new Directory(user, identity));
    }

    static User recipient(MongoTemplate db, String owner, String address) {
        check(address != null && !address.isBlank() && address.length() <= 320);
        var people = db.find(query(where("email").regex("^"+Pattern.quote(address.trim())+"$", "i")
                .and("emailVerified").is(true)).limit(2), User.class);
        if (people.size()!=1 || owner.equals(people.getFirst().getId())) throw missing();
        return people.getFirst();
    }

    public Contact lookup(String owner, String email) {
        var person = recipient(db,owner, email);
        var keys = identity(person.getId());
        if (keys == null) throw missing();
        return new Contact(person.getEmail(), keys.publicKey());
    }

    public List<Access> targets(String owner) {
        return db.find(query(where("owner").is(owner)), Target.class).stream().map(this::access).toList();
    }

    public Access create(String owner, Create req) {
        id(req.targetId());
        check(req.files()!=null && !req.files().isEmpty() && req.files().size()<=50
                && new HashSet<>(req.files()).size()==req.files().size());
        if (req.titleBox()==null) check(req.files().equals(List.of(req.targetId())));
        else encoded(req.titleBox(),29,1024);
        req.files().forEach(VaultSharing::id);
        var ids = req.files().stream().map(f->owner+":"+f).toList();
        check(db.count(query(where("_id").in(ids).and("owner").is(owner)),Stored.class)==ids.size());
        var target = new Target(owner+":"+req.targetId(),owner,req.targetId(),req.titleBox(),
                req.files(),List.of(),Map.of(),UUID.randomUUID().toString());
        return access(db.insert(target));
    }

    private Access access(Target t) {
        return new Access(t.targetId(),t.titleBox(),t.files(),t.grants().stream()
                .map(g->new Permission(g.grantId(),g.role(),g.email(),g.ownerBox())).toList(),t.aliases());
    }

    private Target owned(String owner, String targetId) {
        id(targetId);
        var t = db.findById(owner+":"+targetId,Target.class);
        if(t==null || !owner.equals(t.owner())) throw missing();
        return t;
    }

    // Compare-and-swap prevents an edit racing revocation from restoring stale permissions.
    private void commit(Target t, Update update) {
        var result=db.updateFirst(query(where("_id").is(t.id()).and("revision").is(t.revision())),
                update.set("revision",UUID.randomUUID().toString()),Target.class);
        if(result.getMatchedCount()!=1) throw new ResponseStatusException(CONFLICT);
    }

    public Access invite(String owner, String targetId, Invite req) {
        var t = owned(owner,targetId);
        id(req.grantId());
        check(req.role()!=null && t.grants().size()<100);
        encoded(req.bundle(),29,24000);
        Grant added;
        if(req.contact()!=null) {
            var user=recipient(db,owner,req.contact().email());
            var keys=identity(user.getId());
            check(keys!=null && keys.publicKey().equals(req.contact().publicKey()));
            encoded(req.keyBox(),384,384);
            added=new Grant(req.grantId(),req.role(),user.getId(),user.getEmail(),req.keyBox(),req.bundle(),null,null);
        } else {
            encoded(req.tokenHash(),32,32);
            encoded(req.ownerBox(),60,60);
            added=new Grant(req.grantId(),req.role(),null,null,null,req.bundle(),req.tokenHash(),req.ownerBox());
        }
        if(t.grants().stream().anyMatch(g->Objects.equals(g.recipient(),added.recipient())
                || g.grantId().equals(added.grantId()))) throw new ResponseStatusException(CONFLICT);
        var grants=new ArrayList<>(t.grants());
        grants.add(added);
        commit(t,new Update().set("grants",grants));
        return access(owned(owner,targetId));
    }

    public Access permission(String owner,String targetId,String grantId,Role role) {
        var t=owned(owner,targetId);
        var grants=new ArrayList<>(t.grants());
        var old=grants.stream().filter(g->g.grantId().equals(grantId)).findFirst().orElseThrow(VaultSharing::missing);
        grants.remove(old);
        if(role!=null)grants.add(new Grant(grantId,role,old.recipient(),old.email(),old.keyBox(),
                old.bundle(),old.tokenHash(),old.ownerBox()));
        commit(t,new Update().set("grants",grants));
        return access(owned(owner,targetId));
    }

    public List<Delivery> inbox(String user) {
        var result=new ArrayList<Delivery>();
        for(var target:db.find(query(where("grants.recipient").is(user)),Target.class))
            for(var grant:target.grants())if(user.equals(grant.recipient()))
                result.add(delivery(new Allowed(target,grant)));
        return result;
    }

    private Allowed authorize(String user,String token,String grantId) {
        id(grantId);
        var match=where("grantId").is(grantId);
        if(user!=null)match.and("recipient").is(user);
        else {
            encoded(token,32,32);
            try {
                var hash=MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(token));
                match.and("tokenHash").is(Base64.getEncoder().encodeToString(hash)).and("recipient").is(null);
            } catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
        }
        var target=db.findOne(query(where("grants").elemMatch(match)),Target.class);
        if(target==null)throw missing();
        var grant=target.grants().stream().filter(g->grantId.equals(g.grantId())
                && Objects.equals(user,g.recipient())).findFirst().orElseThrow(VaultSharing::missing);
        return new Allowed(target,grant);
    }

    public Delivery link(String token,String grantId) {
        return delivery(authorize(null,token,grantId));
    }

    private Delivery delivery(Allowed allowed) {
        var t=allowed.target();
        var g=allowed.grant();
        var user=g.recipient()==null?null:db.findById(t.owner(),User.class);
        var ids=t.files().stream().map(f->t.owner()+":"+f).toList();
        var files=db.find(query(where("_id").in(ids).and("owner").is(t.owner())),Stored.class);
        var items=files.stream().map(f->new Item(f.entry().fileId(),f.entry().metadata(),
                t.aliases().get(f.entry().fileId()))).toList();
        return new Delivery(user==null?"a private vault":user.getEmail(),vault.settings(t.owner()).vaultId(),
                t.targetId(),g.grantId(),g.role(),g.keyBox(),g.bundle(),items);
    }

    public byte[] download(String user,String token,String grantId,String fileId) {
        return vault.download(fileOwner(user, token, grantId, fileId), fileId);
    }

    public String fileOwner(String user,String token,String grantId,String fileId) {
        var t=authorize(user,token,grantId).target();
        if(!t.files().contains(fileId))throw missing();
        return t.owner();
    }

    public void rename(String user,String token,String grantId,String fileId,String alias) {
        var allowed=authorize(user,token,grantId);
        if(allowed.grant().role()!=Role.EDITOR)throw new ResponseStatusException(FORBIDDEN);
        if(!allowed.target().files().contains(fileId))throw missing();
        encoded(alias,29,1024);
        commit(allowed.target(),new Update().set("aliases."+fileId,alias));
    }

    public void remove(String owner,String targetId) {
        var t=owned(owner,targetId);
        if(db.remove(query(where("_id").is(t.id()).and("revision").is(t.revision())),Target.class)
                .getDeletedCount()!=1)throw new ResponseStatusException(CONFLICT);
    }

    private static void id(String id) { check(id!=null && id.matches("[a-f0-9]{32}")); }
    static void encoded(String value,int min,int max) {
        check(value!=null && value.length()<=4*((max+2)/3));
        try {
            int size=Base64.getDecoder().decode(value).length;
            check(size>=min && size<=max);
        } catch(IllegalArgumentException e){throw new ResponseStatusException(BAD_REQUEST);}
    }
    private static void check(boolean ok){if(!ok)throw new ResponseStatusException(BAD_REQUEST);}
    private static ResponseStatusException missing(){return new ResponseStatusException(NOT_FOUND);}
}
