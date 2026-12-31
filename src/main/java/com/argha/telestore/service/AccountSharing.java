package com.argha.telestore.service;

import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.Media.EncryptedGrant;
import com.argha.telestore.entity.User;
import com.argha.telestore.service.VaultSharing.*;
import com.argha.telestore.entity.Folder;
import java.time.*;
import org.springframework.beans.factory.annotation.Value;
import java.util.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static com.argha.telestore.service.VaultSharing.encoded;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class AccountSharing {
    @Document("account_share_identities")
    record Directory(@Id String owner, String keyId, Identity identity) {}
    public record Request(String metadata, Invite invite, Instant expiresAt, boolean notifyPeople,String channelBox) {
        public Request(String metadata, Invite invite, Instant expiresAt, boolean notifyPeople) {
            this(metadata,invite,expiresAt,notifyPeople,null);
        }
    }
    public record SharedItem(String fileId,String metadata,String alias,String channelKey,String path) {}
    public record SharedDelivery(String owner,String vaultId,String targetId,String grantId,Role role,
                                 String keyBox,String bundle,List<SharedItem> items) {}
    public record Policy(Role role, Instant expiresAt) {}
    public record Access(String grantId,Role role,String email,String ownerBox,Instant expiresAt,boolean notificationFailed,boolean live) {}
    public record Plan(EncryptedFolderPlan.Snapshot snapshot,List<Access> permissions,boolean tooLarge,String channelBox) {}

    private final Clock clock;
    private final EmailService mail;
    private final String frontend;

    private final MongoTemplate db;
    private final AccountEncryptionService accounts;
    private final EncryptedUploads uploads;
    private final DriveTransactions transactions;

    public AccountSharing(MongoTemplate db, AccountEncryptionService accounts, EncryptedUploads uploads,
                          DriveTransactions transactions, Clock clock, EmailService mail, @Value("${frontend.host-url}") String frontend) {
        this.clock=clock;
        this.mail=mail;
        this.frontend=frontend;
        this.db=db;
        this.accounts=accounts;
        this.uploads=uploads;
        this.transactions=transactions;
    }

    @jakarta.annotation.PostConstruct
    void indexes() {
        for(var type:List.of(Media.class,Folder.class)) for(String field:List.of("recipient","grantId"))
            db.indexOps(type).createIndex(new Index().on("encryptedGrants."+field,Sort.Direction.ASC).sparse());
    }
    private static ResponseStatusException missing(){return new ResponseStatusException(NOT_FOUND);}
    private static void require(boolean ok){if(!ok)throw new ResponseStatusException(BAD_REQUEST);}

    public Identity identity(String user) {
        var d=db.findById(user,Directory.class);
        return d==null?null:d.identity();
    }
    public void publish(String user,String keyId,Identity identity) {
        var settings=accounts.settings(user);
        require(settings!=null && settings.keyId().equals(keyId));
        encoded(identity.publicKey(),422,422);
        encoded(identity.privateBox(),1500,2400);
        db.insert(new Directory(user,keyId,identity));
    }
    public Contact lookup(String owner,String email) {
        var user=VaultSharing.recipient(db,owner,email);
        var identity=identity(user.getId());
        if(identity==null)throw missing();
        return new Contact(user.getEmail(),identity.publicKey());
    }

    private record Scope(String owner,String id,boolean folder) {
        Query queryOwned() {
            var match=where("_id").is(id).and("userId").is(owner).and("trashId").is(null);
            if(!folder)match.and("encryption.fileId").is(EncryptedUploads.cryptoId(id));
            return query(match);
        }
        Class<?> type(){return folder?Folder.class:Media.class;}
    }
    private record Resource(Folder folder,Media media,List<EncryptedGrant> grants) {}
    private Resource owned(Scope scope) {
        var q=scope.queryOwned();
        q.fields().include("userId","encryptedGrants");
        if(scope.folder()) {
            q.fields().include("name","encryptedChannel");
            var folder=db.findOne(q,Folder.class);
            if(folder==null)throw missing();
            return new Resource(folder,null,Objects.requireNonNullElse(folder.getEncryptedGrants(),List.of()));
        }
        q.fields().include("encryption","folderId");
        var media=db.findOne(q,Media.class);
        if(media==null || media.getEncryption()==null)throw missing();
        return new Resource(null,media,Objects.requireNonNullElse(media.getEncryptedGrants(),List.of()));
    }
    private static Role role(EncryptedGrant g) {
        return Role.EDITOR.name().equals(g.role())?Role.EDITOR:Role.VIEWER;
    }
    private static List<Access> permissions(List<EncryptedGrant> list,String failed) {
        return list.stream().map(g->new Access(g.grantId(),role(g),g.email(),g.ownerBox(),
                g.expiresAt(),g.grantId().equals(failed),EncryptedFolderPlan.live(g.members()))).toList();
    }
    public List<Access> access(String owner,String file) {
        return permissions(owned(new Scope(owner,file,false)).grants(),null);
    }
    public Plan plan(String owner,String id) {
        var r=owned(new Scope(owner,id,true));
        var permissions=permissions(r.grants(),null);
        try {
            return new Plan(EncryptedFolderPlan.snapshot(db,r.folder(),null),permissions,false,r.folder().getEncryptedChannel());
        } catch(ResponseStatusException error) {
            if(error.getStatusCode()!=CONTENT_TOO_LARGE)throw error;
            return new Plan(null,permissions,true,r.folder().getEncryptedChannel());
        }
    }

    private void audit(Scope scope,Resource resource,EncryptedGrant grant,String action,Role role) {
        EncryptedHistory.record(db,clock.instant(),scope.owner(),scope.folder()?null:scope.id(),
                scope.folder()?scope.id():resource.media().getFolderId(),scope.owner(),action,
                grant.email(),role==null?null:role.name());
    }
    private void policy(Role role,Instant expiresAt,boolean link) {
        require(role!=null && (expiresAt==null || link && expiresAt.isAfter(clock.instant())));
    }
    private EncryptedGrant grant(String owner,Request request,Map<String,String> members) {
        var invite=request.invite();
        require(invite!=null && VaultService.validId(invite.grantId()));
        policy(invite.role(),request.expiresAt(),invite.contact()==null);
        encoded(invite.bundle(),29,members==null?1024:65536);
        if(invite.contact()!=null) {
            require(invite.tokenHash()==null && invite.ownerBox()==null);
            encoded(invite.keyBox(),384,384);
            var user=VaultSharing.recipient(db,owner,invite.contact().email());
            var identity=identity(user.getId());
            if(identity==null || !identity.publicKey().equals(invite.contact().publicKey()))
                throw new ResponseStatusException(CONFLICT);
            return new EncryptedGrant(invite.grantId(),user.getId(),user.getEmail(),invite.keyBox(),
                    invite.bundle(),null,null,invite.role().name(),null,members);
        }
        require(invite.keyBox()==null);
        encoded(invite.tokenHash(),32,32);
        encoded(invite.ownerBox(),60,60);
        return new EncryptedGrant(invite.grantId(),null,null,null,invite.bundle(),invite.tokenHash(),
                invite.ownerBox(),invite.role().name(),request.expiresAt(),members);
    }
    private void save(Scope scope,List<EncryptedGrant> grants) {
        if(db.updateFirst(scope.queryOwned(),new Update().set("encryptedGrants",grants),scope.type())
                .getMatchedCount()!=1)throw missing();
    }
    public List<Access> invite(String owner,String id,boolean folder,Request request) {
        var scope=new Scope(owner,id,folder);
        var list=transactions.write(()->{
            var resource=owned(scope);
            Map<String,String> members=null;
            if(folder) {
                var plan=EncryptedFolderPlan.snapshot(db,resource.folder(),null);
                if(!plan.revision().equals(request.metadata()))throw new ResponseStatusException(CONFLICT);
                members=plan.versions();
                if(request.channelBox()!=null) {
                    encoded(request.channelBox(),60,60);
                    String box=resource.folder().getEncryptedChannel();
                    if(box!=null && !box.equals(request.channelBox()))throw new ResponseStatusException(CONFLICT);
                    var settings=accounts.settings(owner);
                    require(settings!=null);
                    members.put("live",settings.keyId());
                    for(var f:plan.files()) {
                        require(settings.keyId().equals(f.encryption().keyId()));
                        members.put(f.encryption().fileId(),EncryptedFolderPlan.keyVersion(f.encryption()));
                    }
                    if(box==null)db.updateFirst(scope.queryOwned(),new Update().set("encryptedChannel",request.channelBox()),Folder.class);
                } else require(!plan.files().isEmpty());
            } else if(!resource.media().getEncryption().metadata().equals(request.metadata()))
                throw new ResponseStatusException(CONFLICT);
            var added=grant(owner,request,members);
            var grants=new ArrayList<>(resource.grants());
            if(grants.size()>=100 || grants.stream().anyMatch(g->g.grantId().equals(added.grantId())
                    || Objects.equals(g.recipient(),added.recipient())))throw new ResponseStatusException(CONFLICT);
            grants.add(added);
            save(scope,grants);
            audit(scope,resource,added,added.email()==null?"LINK_CREATED":"SHARED",role(added));
            return grants;
        });
        // Send once, only after the retryable transaction has committed.
        var added=list.getLast();
        if(request.notifyPeople() && added.email()!=null) {
            try {
                mail.sendShareEmail(added.email(),"An encrypted "+(folder?"folder":"file")+" was shared with you on TeleStore.\n"
                        +"Access level: "+(role(added)==Role.EDITOR?"Editor":"Viewer")+".\n\n"
                        +"Sign in and unlock account encryption under Shared.\n"+frontend+"/drive/shared");
            } catch(RuntimeException failed) {
                return permissions(list,added.grantId());
            }
        }
        return permissions(list,null);
    }
    public List<Access> change(String owner,String id,boolean folder,String grant,Policy policy) {
        var scope=new Scope(owner,id,folder);
        return transactions.write(()->{
            var resource=owned(scope);
            var list=new ArrayList<>(resource.grants());
            var g=list.stream().filter(item->item.grantId().equals(grant)).findFirst().orElseThrow(AccountSharing::missing);
            list.remove(g);
            if(policy!=null) {
                policy(policy.role(),policy.expiresAt(),g.recipient()==null);
                list.add(new EncryptedGrant(g.grantId(),g.recipient(),g.email(),g.keyBox(),g.bundle(),g.tokenHash(),
                        g.ownerBox(),policy.role().name(),policy.expiresAt(),g.members()));
            }
            save(scope,list);
            audit(scope,resource,g,policy==null?"REVOKED":"ACCESS_CHANGED",policy==null?null:policy.role());
            return permissions(list,null);
        });
    }
    private static String alias(Map<String,String> names,String file) {
        return names==null?null:names.get(file);
    }
    private SharedDelivery delivery(Media m,EncryptedGrant g,String sender) {
        var e=m.getEncryption();
        return new SharedDelivery(sender,"account/"+m.getUserId()+"/"+e.keyId(),e.fileId(),g.grantId(),
                role(g),g.keyBox(),g.bundle(),List.of(new SharedItem(e.fileId(),e.metadata(),alias(m.getEncryptedAliases(),e.fileId()),null,null)));
    }
    private SharedDelivery delivery(Folder root,EncryptedGrant g,String sender) {
        if(g.members()==null)return null;
        var plan=EncryptedFolderPlan.snapshot(db,root,g.members());
        boolean live=EncryptedFolderPlan.live(g.members());
        if(!live && plan.files().isEmpty())return null;
        var items=plan.files().stream().map(f->new SharedItem(f.encryption().fileId(),f.encryption().metadata(),
                alias(root.getEncryptedAliases(),f.encryption().fileId()),live?f.channelKey():null,live?f.path():null)).toList();
        String keyId=live?g.members().get("live"):plan.files().getFirst().encryption().keyId();
        return new SharedDelivery(sender,"account/"+root.getUserId()+"/"+keyId,"folder-"+root.getId(),
                g.grantId(),role(g),g.keyBox(),g.bundle(),items);
    }
    private String sender(String id) {
        var account=db.findById(id,User.class);
        return account==null?"My Drive":account.getEmail();
    }
    private boolean active(EncryptedGrant g) {
        return g.expiresAt()==null || g.expiresAt().isAfter(clock.instant());
    }
    private static Query projection(Query q) {
        q.fields().include("userId","encryption","encryptedGrants","encryptedAliases","name","encryptedChannel");
        return q;
    }
    public List<SharedDelivery> inbox(String user) {
        var senders=new HashMap<String,String>();
        var result=new ArrayList<SharedDelivery>();
        var files=projection(query(where("encryptedGrants.recipient").is(user).and("trashId").is(null).and("encryption").ne(null)));
        for(var media:db.find(files,Media.class))
            for(var grant:media.getEncryptedGrants()) if(user.equals(grant.recipient()) && active(grant))
                result.add(delivery(media,grant,senders.computeIfAbsent(media.getUserId(),this::sender)));
        var folders=projection(query(where("encryptedGrants.recipient").is(user).and("trashId").is(null)));
        for(var folder:db.find(folders,Folder.class))
            for(var grant:folder.getEncryptedGrants()) if(user.equals(grant.recipient()) && active(grant)) {
                var value=delivery(folder,grant,senders.computeIfAbsent(folder.getUserId(),this::sender));
                if(value!=null)result.add(value);
            }
        return result;
    }

    private record Credential(String grant,String user,String hash) {}
    private Credential credential(String grant,String user,String token) {
        require(VaultService.validId(grant) && (user==null)!=(token==null));
        if(user!=null)return new Credential(grant,user,null);
        encoded(token,32,32);
        return new Credential(grant,null,EncryptedFolderPlan.hash(Base64.getDecoder().decode(token)));
    }
    private Query allowed(Credential c,boolean editor) {
        var match=where("grantId").is(c.grant()).and("recipient").is(c.user()).and("tokenHash").is(c.hash());
        if(editor)match.and("role").is(Role.EDITOR.name());
        match.orOperator(where("expiresAt").is(null),where("expiresAt").gt(clock.instant()));
        return query(where("encryptedGrants").elemMatch(match).and("trashId").is(null));
    }
    private EncryptedGrant authorized(List<EncryptedGrant> list,Credential c) {
        if(list==null)throw missing();
        return list.stream().filter(g->c.grant().equals(g.grantId()) && Objects.equals(c.user(),g.recipient())
                && Objects.equals(c.hash(),g.tokenHash()) && active(g)).findFirst().orElseThrow(AccountSharing::missing);
    }
    public SharedDelivery link(String grant,String token) {
        var c=credential(grant,null,token);
        var folder=db.findOne(projection(allowed(c,false)),Folder.class);
        if(folder!=null) {
            var result=delivery(folder,authorized(folder.getEncryptedGrants(),c),"Encrypted My Drive folder");
            if(result==null)throw missing();
            return result;
        }
        var m=db.findOne(projection(allowed(c,false).addCriteria(where("encryption").ne(null))),Media.class);
        if(m==null || m.getEncryption()==null)throw missing();
        return delivery(m,authorized(m.getEncryptedGrants(),c),"Encrypted My Drive link");
    }
    public byte[] download(String user,String token,String grant,String file,int part) {
        require(VaultService.validId(file));
        var c=credential(grant,user,token);
        var folder=db.findOne(projection(allowed(c,false)),Folder.class);
        if(folder==null)return sharedPart(allowed(c,false).addCriteria(where("encryption.fileId").is(file)),part,user);
        var g=authorized(folder.getEncryptedGrants(),c);
        var member=EncryptedFolderPlan.member(db,folder,g.members(),file);
        // Recheck after walking the parent chain, before fetching the Telegram pointer.
        if(!db.exists(allowed(c,false).addCriteria(where("_id").is(folder.getId())),Folder.class))throw missing();
        return sharedPart(member,part,user);
    }

    private byte[] sharedPart(Query q,int part,String actor) {
        // Record only successful reads of the first part, not every range request.
        if(part!=0)return uploads.readPart(q,part);
        var target=Query.of(q);
        target.fields().include("userId","folderId");
        var m=db.findOne(target,Media.class);
        var bytes=uploads.readPart(q,part);
        if(m!=null)EncryptedHistory.fileEvent(db,clock.instant(),m,actor,"ACCESSED");
        return bytes;
    }

    public void rename(String user,String token,String grant,String file,String alias) {
        require(VaultService.validId(file));
        encoded(alias,29,1024);
        var c=credential(grant,user,token);
        transactions.write(()->{
            var root=db.findOne(projection(allowed(c,false)),Folder.class);
            var q=allowed(c,true);
            Query target;
            if(root!=null) {
                var g=authorized(root.getEncryptedGrants(),c);
                if(role(g)!=Role.EDITOR)throw new ResponseStatusException(FORBIDDEN);
                target=EncryptedFolderPlan.member(db,root,g.members(),file);
                q.addCriteria(where("_id").is(root.getId()));
            } else target=q.addCriteria(where("encryption.fileId").is(file));
            if(db.updateFirst(q,new Update().set("encryptedAliases."+file,alias),root==null?Media.class:Folder.class)
                    .getMatchedCount()!=1)throw new ResponseStatusException(FORBIDDEN);
            target.fields().include("userId","folderId");
            var m=db.findOne(target,Media.class);
            if(m!=null)EncryptedHistory.fileEvent(db,clock.instant(),m,user,"RENAMED");
            return true;
        });
    }

    public record Pending(String folder,String channelBox,Media.Encryption encryption) {}
    public record Binding(String folder,String channelBox,String file,String metadata,String channelKey) {}

    public List<Pending> pending(String owner) {
        var result=new ArrayList<Pending>();
        var q=query(where("userId").is(owner).and("trashId").is(null).and("encryptedChannel").ne(null)
                .and("encryptedGrants.members.live").exists(true));
        for(var root:db.find(q,Folder.class)) {
            var grants=root.getEncryptedGrants().stream().filter(g->active(g) && EncryptedFolderPlan.live(g.members())).toList();
            if(grants.isEmpty())continue;
            for(var f:EncryptedFolderPlan.unbound(db,root).files()) {
                var e=f.encryption();
                if(grants.stream().anyMatch(g->e.keyId().equals(g.members().get("live"))
                        && !EncryptedFolderPlan.keyVersion(e).equals(g.members().get(e.fileId()))))
                    result.add(new Pending(root.getId(),root.getEncryptedChannel(),e));
                if(result.size()==100)return result;
            }
        }
        return result;
    }
    public void bind(String owner,Binding b) {
        require(VaultService.validId(b.file()));
        encoded(b.channelKey(),60,60);
        transactions.write(()->{
            var root=owned(new Scope(owner,b.folder(),true)).folder();
            if(root.getEncryptedChannel()==null || !root.getEncryptedChannel().equals(b.channelBox()))
                throw new ResponseStatusException(CONFLICT);
            var m=db.findOne(query(where("userId").is(owner).and("encryption.fileId").is(b.file())
                    .and("encryption.metadata").is(b.metadata()).and("trashId").is(null)),Media.class);
            if(m==null || root.getEncryptedGrants()==null || root.getEncryptedGrants().stream().noneMatch(
                    g->active(g) && EncryptedFolderPlan.live(g.members()) && m.getEncryption().keyId().equals(g.members().get("live"))))
                throw missing();
            var q=EncryptedFolderPlan.member(db,root,Map.of(b.file(),EncryptedFolderPlan.version(m.getEncryption())),b.file());
            if(!transactions.touchParent(owner,root.getId()))throw missing();
            if(EncryptedFolderPlan.channel(m,root.getId())==null) {
                db.updateFirst(q,new Update().set("encryptedFolderKeys."+root.getId(),b.channelKey()),Media.class);
                EncryptedHistory.fileEvent(db,clock.instant(),m,owner,"SYNCED");
            }
            return true;
        });
    }

    record Editor(String owner,Folder root,Media media,String keyId) {}
    Editor editor(String actor,String token,String grant,String file,String expected) {
        require(actor!=null && VaultService.validId(file));
        // Owners can stage a new version only against an existing file in their own account.
        if("owner".equals(grant) && token==null && expected!=null) {
            var own=db.findOne(query(where("userId").is(actor).and("trashId").is(null)
                    .and("encryption.fileId").is(file)),Media.class);
            if(own==null || !actor.equals(own.getUserId()) || own.getEncryption()==null)throw missing();
            if(!expected.equals(own.getEncryption().metadata()))throw new ResponseStatusException(CONFLICT);
            return new Editor(actor,null,own,own.getEncryption().keyId());
        }
        var c=credential(grant,token==null?actor:null,token);
        var root=db.findOne(projection(allowed(c,true)),Folder.class);
        Media media;
        if(root!=null) {
            var g=authorized(root.getEncryptedGrants(),c);
            if(role(g)!=Role.EDITOR || !EncryptedFolderPlan.live(g.members()) || root.getEncryptedChannel()==null)
                throw new ResponseStatusException(FORBIDDEN);
            if(expected==null)return new Editor(root.getUserId(),root,null,g.members().get("live"));
            media=db.findOne(EncryptedFolderPlan.member(db,root,g.members(),file),Media.class);
        } else {
            if(expected==null)throw new ResponseStatusException(FORBIDDEN);
            media=db.findOne(allowed(c,true).addCriteria(where("encryption.fileId").is(file)),Media.class);
            if(media==null || role(authorized(media.getEncryptedGrants(),c))!=Role.EDITOR)
                throw new ResponseStatusException(FORBIDDEN);
        }
        if(media==null || media.getEncryption()==null || !expected.equals(media.getEncryption().metadata()))
            throw new ResponseStatusException(CONFLICT);
        return new Editor(media.getUserId(),root,media,media.getEncryption().keyId());
    }
}
