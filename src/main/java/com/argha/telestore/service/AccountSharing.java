package com.argha.telestore.service;

import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.Media.EncryptedGrant;
import com.argha.telestore.entity.User;
import com.argha.telestore.service.VaultSharing.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
    public record Request(String metadata, Invite invite) {}

    private final MongoTemplate db;
    private final AccountEncryptionService accounts;
    private final EncryptedUploads uploads;
    private final DriveTransactions transactions;

    public AccountSharing(MongoTemplate db, AccountEncryptionService accounts, EncryptedUploads uploads,
                          DriveTransactions transactions) {
        this.db=db;
        this.accounts=accounts;
        this.uploads=uploads;
        this.transactions=transactions;
    }

    @jakarta.annotation.PostConstruct
    void indexes() {
        for(String field:List.of("recipient","grantId"))
            db.indexOps(Media.class).createIndex(new Index().on("encryptedGrants."+field,Sort.Direction.ASC).sparse());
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

    private static Query live(Criteria criteria) {
        return query(criteria.and("trashId").is(null).and("encryption").ne(null));
    }
    private Media find(Query q) {
        q.fields().include("userId","encryption","encryptedGrants");
        var m=db.findOne(q,Media.class);
        if(m==null || m.getEncryption()==null)throw missing();
        return m;
    }
    private static Query owned(String owner,String id) {
        return live(where("_id").is(id).and("userId").is(owner)
                .and("encryption.fileId").is(EncryptedUploads.cryptoId(id)));
    }
    private static List<EncryptedGrant> grants(Media m) {
        return m.getEncryptedGrants()==null?List.of():m.getEncryptedGrants();
    }
    private static List<Permission> permissions(List<EncryptedGrant> list) {
        return list.stream().map(g->new Permission(g.grantId(),Role.VIEWER,g.email(),g.ownerBox())).toList();
    }
    public List<Permission> access(String owner,String file) {
        return permissions(grants(find(owned(owner,file))));
    }
    private EncryptedGrant grant(String owner,Invite invite) {
        require(invite!=null && VaultService.validId(invite.grantId()) && invite.role()==Role.VIEWER);
        encoded(invite.bundle(),29,1024);
        if(invite.contact()!=null) {
            require(invite.tokenHash()==null && invite.ownerBox()==null);
            encoded(invite.keyBox(),384,384);
            var user=VaultSharing.recipient(db,owner,invite.contact().email());
            var identity=identity(user.getId());
            if(identity==null || !identity.publicKey().equals(invite.contact().publicKey()))
                throw new ResponseStatusException(CONFLICT);
            return new EncryptedGrant(invite.grantId(),user.getId(),user.getEmail(),invite.keyBox(),
                    invite.bundle(),null,null);
        }
        require(invite.keyBox()==null);
        encoded(invite.tokenHash(),32,32);
        encoded(invite.ownerBox(),60,60);
        return new EncryptedGrant(invite.grantId(),null,null,null,invite.bundle(),invite.tokenHash(),invite.ownerBox());
    }
    public List<Permission> invite(String owner,String file,Request request) {
        return transactions.write(()->{
            var m=find(owned(owner,file));
            if(!m.getEncryption().metadata().equals(request.metadata()))throw new ResponseStatusException(CONFLICT);
            var added=grant(owner,request.invite());
            var list=new ArrayList<>(grants(m));
            if(list.size()>=100 || list.stream().anyMatch(g->g.grantId().equals(added.grantId())
                    || Objects.equals(g.recipient(),added.recipient())))throw new ResponseStatusException(CONFLICT);
            list.add(added);
            return update(owner,file,list);
        });
    }
    public List<Permission> revoke(String owner,String file,String id) {
        return transactions.write(()->{
            var list=new ArrayList<>(grants(find(owned(owner,file))));
            if(!list.removeIf(g->g.grantId().equals(id)))throw missing();
            return update(owner,file,list);
        });
    }
    private List<Permission> update(String owner,String file,List<EncryptedGrant> list) {
        if(db.updateFirst(owned(owner,file),new Update().set("encryptedGrants",list),Media.class)
                .getMatchedCount()!=1)throw missing();
        return permissions(list);
    }
    private Delivery delivery(Media m,EncryptedGrant g,String sender) {
        var e=m.getEncryption();
        return new Delivery(sender,"account/"+m.getUserId()+"/"+e.keyId(),e.fileId(),g.grantId(),
                Role.VIEWER,g.keyBox(),g.bundle(),List.of(new Item(e.fileId(),e.metadata(),null)));
    }
    public List<Delivery> inbox(String user) {
        var q=live(where("encryptedGrants.recipient").is(user));
        q.fields().include("userId","encryption","encryptedGrants");
        var senders=new HashMap<String,String>();
        var result=new ArrayList<Delivery>();
        for(var media:db.find(q,Media.class)) {
            for(var grant:grants(media)) if(user.equals(grant.recipient())) {
                var sender=senders.computeIfAbsent(media.getUserId(),id->{
                    var account=db.findById(id,User.class);
                    return account==null?"My Drive":account.getEmail();
                });
                result.add(delivery(media,grant,sender));
            }
        }
        return result;
    }
    private static String verifier(String token) {
        encoded(token,32,32);
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(Base64.getDecoder().decode(token)));
        } catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static Query allowed(String grant,String user,String hash) {
        require(VaultService.validId(grant));
        var match=where("grantId").is(grant).and("recipient").is(user).and("tokenHash").is(hash);
        return live(where("encryptedGrants").elemMatch(match));
    }
    public Delivery link(String grant,String token) {
        String hash=verifier(token);
        var m=find(allowed(grant,null,hash));
        var g=grants(m).stream().filter(item->grant.equals(item.grantId()) && item.recipient()==null
                && hash.equals(item.tokenHash())).findFirst().orElseThrow(AccountSharing::missing);
        return delivery(m,g,"Encrypted My Drive link");
    }
    public byte[] download(String user,String token,String grant,String file,int part) {
        require(VaultService.validId(file) && (user==null)!=(token==null));
        var q=allowed(grant,user,user==null?verifier(token):null);
        return uploads.readPart(q.addCriteria(where("encryption.fileId").is(file)),part);
    }
}

