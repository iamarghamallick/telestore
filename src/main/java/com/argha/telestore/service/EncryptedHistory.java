package com.argha.telestore.service;

import com.argha.telestore.entity.*;
import java.time.*;
import java.util.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class EncryptedHistory {
    @Document("account_versions")
    record Version(@Id String id,String owner,String file,String keyVersion,String metadata,long size,
                   Instant created,String author,Instant archived,List<TelegramMedia> parts) {}
    @Document("account_activity")
    record Event(@Id String id,String owner,String file,Set<String> folders,Instant at,
                 String actor,String action,String recipient,String role) {}

    public record Revision(String id,String metadata,long size,Instant created,String author) {}
    public record Activity(Instant at,String actor,String action,String file,String recipient,String role) {}
    public record History(Revision current,List<Revision> versions,List<Activity> activity,Map<String,Media.Encryption> files) {}

    private final MongoTemplate db;
    private final DriveTransactions tx;
    private final TelegramService telegram;
    private final Clock clock;

    public EncryptedHistory(MongoTemplate db,DriveTransactions tx,TelegramService telegram,Clock clock) {
        this.db=db;
        this.tx=tx;
        this.telegram=telegram;
        this.clock=clock;
    }
    @jakarta.annotation.PostConstruct
    void indexes() {
        db.indexOps(Version.class).createIndex(new Index().on("owner",Sort.Direction.ASC)
                .on("file",Sort.Direction.ASC).on("archived",Sort.Direction.DESC));
        for(String target:List.of("file","folders"))
            db.indexOps(Event.class).createIndex(new Index().on("owner",Sort.Direction.ASC)
                    .on(target,Sort.Direction.ASC).on("at",Sort.Direction.DESC));
    }

    private static String uuid(){return UUID.randomUUID().toString();}
    private static ResponseStatusException missing(){return new ResponseStatusException(NOT_FOUND);}
    private static Instant created(Media m) {
        return m.getVersionCreated()==null?m.getCreatedAt():m.getVersionCreated();
    }
    private static String author(Media m) {
        return m.getVersionAuthor()==null?m.getUserId():m.getVersionAuthor();
    }

    // Caller owns the transaction. Only the current Media record holds the owner's wrapped key.
    static void archive(MongoTemplate db,Media m,Instant now) {
        var e=m.getEncryption();
        db.insert(new Version(uuid(),m.getUserId(),m.getId(),EncryptedFolderPlan.keyVersion(e),
                e.metadata(),m.getSize(),created(m),author(m),now,m.documents().toList()));
    }

    // Store opaque target IDs, never names, passwords, link tokens or aliases.
    static void record(MongoTemplate db,Instant at,String owner,String file,String folder,
                       String actor,String action,String recipient,String role) {
        var folders=new LinkedHashSet<String>();
        while(folder!=null && folders.add(folder)) {
            var q=query(where("_id").is(folder).and("userId").is(owner));
            q.fields().include("parentFolderId");
            var parent=db.findOne(q,Folder.class);
            folder=parent==null?null:parent.getParentFolderId();
        }
        db.insert(new Event(uuid(),owner,file,folders,at,actor,action,recipient,role));
    }
    static void fileEvent(MongoTemplate db,Instant at,Media m,String actor,String action) {
        record(db,at,m.getUserId(),m.getId(),m.getFolderId(),actor,action,null,null);
    }
    private Media current(String owner,String id) {
        var m=db.findOne(query(where("_id").is(id).and("userId").is(owner).and("trashId").is(null)
                .and("encryption.fileId").is(EncryptedUploads.cryptoId(id))),Media.class);
        if(m==null || m.getEncryption()==null)throw missing();
        return m;
    }
    private Query versions(Media m) {
        return query(where("owner").is(m.getUserId()).and("file").is(m.getId())
                .and("keyVersion").is(EncryptedFolderPlan.keyVersion(m.getEncryption())));
    }
    private String person(String owner,String actor,Map<String,String> names) {
        if(actor==null)return "Link visitor";
        if(owner.equals(actor))return "You";
        return names.computeIfAbsent(actor,id->{
            var user=db.findById(id,User.class);
            return user==null?"Former user":user.getEmail();
        });
    }
    public History list(String owner,String id,boolean folder) {
        var names=new HashMap<String,String>();
        Revision head=null;
        var previous=new ArrayList<Revision>();
        if(folder) {
            if(!db.exists(query(where("_id").is(id).and("userId").is(owner)
                    .and("trashId").is(null)),Folder.class))throw missing();
        } else {
            var m=current(owner,id);
            head=new Revision(null,m.getEncryption().metadata(),m.getSize(),created(m),person(owner,author(m),names));
            var q=versions(m).with(Sort.by(Sort.Direction.DESC,"archived"));
            q.fields().exclude("parts");
            for(var v:db.find(q,Version.class))
                previous.add(new Revision(v.id(),v.metadata(),v.size(),v.created(),person(owner,v.author(),names)));
        }
        var events=query(where("owner").is(owner).and(folder?"folders":"file").is(id))
                .with(Sort.by(Sort.Direction.DESC,"at")).limit(100);
        var activity=db.find(events,Event.class).stream().map(e->new Activity(e.at(),person(owner,e.actor(),names),
                e.action(),e.file(),e.recipient(),e.role())).toList();
        var files=new HashMap<String,Media.Encryption>();
        if(folder) {
            var ids=activity.stream().map(Activity::file).filter(Objects::nonNull).distinct().toList();
            if(!ids.isEmpty()) {
                var q=query(where("_id").in(ids).and("userId").is(owner).and("trashId").is(null)
                        .and("encryption").ne(null));
                q.fields().include("encryption");
                for(var m:db.find(q,Media.class))files.put(m.getId(),m.getEncryption());
            }
        }
        return new History(head,previous,activity,files);
    }
    public byte[] part(String owner,String id,String version,int index) {
        if(index<0 || index>=VaultChunks.LIMIT)throw new ResponseStatusException(BAD_REQUEST);
        var q=versions(current(owner,id)).addCriteria(where("_id").is(version));
        q.fields().include("size").slice("parts",index,1);
        var v=db.findOne(q,Version.class);
        if(v==null || v.parts()==null || v.parts().isEmpty())throw missing();
        long length=VaultChunks.length(v.size(),index);
        var remote=telegram.getFile(v.parts().getFirst().getFileId());
        var bytes=telegram.downloadFile(remote.getFilePath());
        if(bytes==null || bytes.length!=length)throw new ResponseStatusException(BAD_GATEWAY);
        return bytes;
    }
    public void restore(String owner,String id,String version,String expected) {
        tx.write(()->{
            var m=current(owner,id);
            var e=m.getEncryption();
            if(!e.metadata().equals(expected))throw new ResponseStatusException(CONFLICT);
            var v=db.findOne(versions(m).addCriteria(where("_id").is(version)),Version.class);
            if(v==null)throw missing();
            if(v.parts().size()!=Math.max(1,(v.size()+VaultChunks.CHUNK-1)/VaultChunks.CHUNK))
                throw new ResponseStatusException(CONFLICT);
            Instant now=clock.instant();
            archive(db,m,now);
            m.setEncryption(new Media.Encryption(e.keyId(),e.fileId(),v.metadata(),e.wrappedKey()));
            m.setMedia(null);
            m.setAdditionalParts(v.parts());
            m.setSize(v.size());
            m.setVersionAuthor(v.author());
            m.setVersionCreated(v.created());
            m.setUpdatedAt(now);
            m.setEncryptedThumbnail(null);
            db.save(m);
            // Move the selected revision to current. Each pointer set has exactly one owner.
            db.remove(v);
            fileEvent(db,now,m,owner,"RESTORED");
            return true;
        });
    }
    static List<TelegramMedia> purge(MongoTemplate db,String owner,Collection<String> files) {
        if(files.isEmpty())return List.of();
        var q=query(where("owner").is(owner).and("file").in(files));
        var parts=db.find(q,Version.class).stream().flatMap(v->v.parts().stream()).toList();
        db.remove(q,Version.class);
        db.remove(q,Event.class);
        return parts;
    }
}
