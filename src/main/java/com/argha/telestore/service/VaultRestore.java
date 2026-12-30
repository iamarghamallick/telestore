package com.argha.telestore.service;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.VaultMoves.*;
import com.argha.telestore.service.VaultService.Stored;
import com.argha.telestore.service.impl.MediaServiceImpl;
import com.argha.telestore.service.impl.TelegramServiceImpl;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;
import org.bson.types.ObjectId;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
@EnableScheduling
public class VaultRestore {
    private final MongoTemplate db;
    private final DriveTransactions transactions;
    private final VaultService vault;
    private final TelegramServiceImpl telegram;
    private final Clock clock;
    private final VaultMoves moves;

    public VaultRestore(MongoTemplate db, DriveTransactions transactions, VaultService vault,
            TelegramServiceImpl telegram, Clock clock, VaultMoves moves) {
        this.db=db;
        this.transactions=transactions;
        this.vault=vault;
        this.telegram=telegram;
        this.clock=clock;
        this.moves=moves;
    }

    // A stage never appears in My Drive. No filename or key is required for the read-back.
    @Document("vault_restore_parts")
    record Stage(@Id String id, String owner, String batch, VaultService.Entry entry,
                 TelegramMedia pointer, String digest, long size, Instant expires) {}
    public record Copy(VaultService.Entry entry, String name, String type, long size, List<String> digests) {}
    public record Label(String folderId, String titleBox, String name) {}
    public record Commit(String vaultId, String batch, String root, List<Label> folders, List<Copy> files) {}

    @jakarta.annotation.PostConstruct
    void indexes() {
        db.indexOps(Stage.class).createIndex(new Index().on("expires",Sort.Direction.ASC));
        db.indexOps(Stage.class).createIndex(new Index().on("owner",Sort.Direction.ASC).on("batch",Sort.Direction.ASC));
    }

    private static void require(boolean ok) {
        if(!ok) throw new ResponseStatusException(CONFLICT);
    }

    private static String key(String owner,String batch,String file,int index) {
        require(VaultService.validId(batch) && VaultService.validId(file) && index>=0 && index<VaultChunks.LIMIT);
        return owner+":"+batch+":"+file+":"+index;
    }

    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private Stored source(String owner,String file) {
        require(VaultService.validId(file));
        var stored=db.findById(owner+":"+file,Stored.class);
        require(stored!=null && owner.equals(stored.owner()) && file.equals(stored.entry().fileId()));
        return stored;
    }

    // Use the same part boundaries as the encrypted source. Legacy files have a single part.
    public byte[] stage(String owner,String batch,String file,int part,MultipartFile upload) throws IOException {
        var id=key(owner,batch,file,part);
        var original=source(owner,file);
        require(!db.exists(query(where("_id").is(id)),Stage.class));
        if(original.pointer()==null) {
            var q=query(where("_id").is(original.id()));
            q.fields().exclude("parts","leases");
            var m=db.findOne(q,VaultChunks.Manifest.class);
            require(m!=null && owner.equals(m.owner()) && m.complete() && original.entry().equals(m.entry())
                    && upload.getSize()==VaultChunks.length(m.size(),part)-28);
        } else {
            require(part==0 && upload.getSize()<=20_000_000 && upload.getSize()+28==vault.download(owner,file).length);
        }
        byte[] plain=upload.getBytes();
        String digest=hash(plain);
        // Telegram rejects empty documents. Drive can represent an empty file with no pointer.
        TelegramMedia pointer=plain.length==0?null:telegram.uploadDocument(upload);
        try {
            db.insert(new Stage(id,owner,batch,original.entry(),pointer,null,plain.length,
                    clock.instant().plus(Duration.ofHours(12))));
        } catch(RuntimeException e) {
            if(pointer!=null && e instanceof org.springframework.dao.DuplicateKeyException)
                moves.cleanup(owner,queue(owner,pointer));
            throw e;
        }
        byte[] saved=pointer==null?new byte[0]:
                telegram.downloadFile(telegram.getFile(pointer.getFileId()).getFilePath());
        require(Arrays.equals(plain,saved));
        require(db.updateFirst(query(where("_id").is(id).and("owner").is(owner).and("pointer").is(pointer)),
                new Update().set("digest",digest),Stage.class).getMatchedCount()==1);
        return saved;
    }

    private String queue(String owner,TelegramMedia pointer) {
        require(pointer!=null && pointer.getChatId()!=null && pointer.getMessageId()!=null);
        String id=UUID.randomUUID().toString();
        db.insert(new Cleanup(id,owner,pointer.getChatId(),pointer.getMessageId()));
        return id;
    }

    // Claiming a stage and scheduling its disposal must conflict with a simultaneous commit.
    private void discard(Stage stage) {
        var id=transactions.write(()->{
            var claimed=db.findAndRemove(query(where("_id").is(stage.id()).and("owner").is(stage.owner())),Stage.class);
            return claimed==null || claimed.pointer()==null ? null : queue(stage.owner(),claimed.pointer());
        });
        if(id!=null) moves.cleanup(stage.owner(),id);
    }
    public void cancel(String owner,String batch) {
        require(VaultService.validId(batch));
        db.find(query(where("owner").is(owner).and("batch").is(batch)),Stage.class).forEach(this::discard);
    }
    @Scheduled(fixedDelay=600000)
    public void expire() {
        db.find(query(where("expires").lte(clock.instant())).limit(100),Stage.class).forEach(this::discard);
    }

    private static String name(String value) {
        require(value!=null && !value.isBlank() && value.length()<=1024 && value.chars().noneMatch(Character::isISOControl));
        return value;
    }

    public List<String> commit(String owner,Commit request) {
        return transactions.write(()->finish(owner,request));
    }

    private List<String> finish(String owner,Commit r) {
        var settings=vault.settings(owner);
        require(settings!=null && settings.vaultId().equals(r.vaultId()) && VaultService.validId(r.batch()));
        var labels=new HashMap<String,Label>();
        for(var l:r.folders()) require(labels.put(l.folderId(),l)==null);
        var parents=new HashMap<String,String>();
        var directories=db.find(query(where("owner").is(owner)),Directory.class);
        var removed=new HashSet<String>();
        if(r.root()!=null) {
            var todo=new ArrayDeque<String>();
            todo.add(r.root());
            while(!todo.isEmpty()) {
                String id=todo.remove();
                require(removed.add(id));
                var dir=directories.stream().filter(d->d.folder().folderId().equals(id)).findFirst().orElseThrow(
                        ()->new ResponseStatusException(CONFLICT));
                var f=dir.folder();
                var label=labels.get(id);
                require(label!=null && f.titleBox().equals(label.titleBox()));
                String parent=parents.get(id);
                Folder folder=new Folder();
                folder.setId(new ObjectId().toHexString());
                folder.setUserId(owner);
                folder.setName(name(label.name()));
                folder.setParentFolderId(parent);
                folder.setCreatedAt(clock.instant());
                folder.setUpdatedAt(clock.instant());
                db.insert(folder);
                Folder saved=db.findById(folder.getId(),Folder.class);
                require(saved!=null && owner.equals(saved.getUserId()) && folder.getName().equals(saved.getName())
                        && Objects.equals(parent,saved.getParentFolderId()));
                for(String file:f.files()) require(parents.put(file,folder.getId())==null);
                for(var child:directories) if(id.equals(child.folder().parent())) {
                    parents.put(child.folder().folderId(),folder.getId());
                    todo.add(child.folder().folderId());
                }
            }
            removed.forEach(parents::remove);
            require(parents.size()==r.files().size());
        } else require(r.files().size()==1);
        require(removed.equals(labels.keySet()));

        var pending=new ArrayList<String>();
        var files=new HashSet<String>();
        for(Copy copy:r.files()) {
            String file=copy.entry().fileId();
            require(files.add(file) && (r.root()==null || parents.containsKey(file)));
            publish(owner,r.batch(),copy,parents.get(file),pending);
        }
        for(var d:directories) {
            if(removed.contains(d.folder().folderId())) db.remove(d);
            else if(!Collections.disjoint(d.folder().files(),files))
                db.updateFirst(query(where("_id").is(d.id())),new Update().pullAll("folder.files",files.toArray()),Directory.class);
        }
        if(!files.isEmpty()) {
            for(var target:db.find(query(where("owner").is(owner).and("files").in(files)),VaultSharing.Target.class)) {
                var remaining=target.files().stream().filter(id->!files.contains(id)).toList();
                if(remaining.isEmpty()) db.remove(target);
                else {
                    var aliases=new HashMap<>(target.aliases());
                    files.forEach(aliases::remove);
                    db.updateFirst(query(where("_id").is(target.id())),new Update().set("files",remaining)
                            .set("aliases",aliases).set("revision",UUID.randomUUID().toString()),VaultSharing.Target.class);
                }
            }
        }
        return pending;
    }

    private void publish(String owner,String batch,Copy copy,String parent,List<String> pending) {
        String file=copy.entry().fileId();
        Stored stored=source(owner,file);
        require(stored.entry().equals(copy.entry()));
        VaultChunks.Manifest manifest=null;
        int count=1;
        if(stored.pointer()==null) {
            manifest=db.findById(stored.id(),VaultChunks.Manifest.class);
            require(manifest!=null && owner.equals(manifest.owner()) && manifest.complete()
                    && manifest.entry().equals(stored.entry()) && manifest.size()==copy.size());
            count=manifest.count();
        }
        require(count>0 && count==copy.digests().size());
        var parts=new ArrayList<TelegramMedia>();
        long total=0;
        for(int i=0;i<count;i++) {
            var stage=db.findAndRemove(query(where("_id").is(key(owner,batch,file,i))),Stage.class);
            require(stage!=null && owner.equals(stage.owner()) && stage.entry().equals(copy.entry())
                    && stage.expires().isAfter(clock.instant()) && stage.digest()!=null
                    && stage.digest().equals(copy.digests().get(i)) && (stage.size()==0 || stage.pointer()!=null));
            if(stage.pointer()!=null) parts.add(stage.pointer());
            total+=stage.size();
        }
        require(total==copy.size());
        String type=copy.type()==null || copy.type().isBlank()?"application/octet-stream":name(copy.type());
        org.springframework.http.MediaType.parseMediaType(type);
        var media=Media.builder().id(new ObjectId().toHexString()).userId(owner).folderId(parent)
                .filename(name(copy.name())).mimeType(type).mediaType(MediaServiceImpl.determineMediaType(type))
                .extension(MediaServiceImpl.getExtension(copy.name())).size(total).createdAt(clock.instant())
                .updatedAt(clock.instant()).media(parts.isEmpty()?null:parts.getFirst())
                .additionalParts(parts.size()>1?List.copyOf(parts.subList(1,parts.size())):null).build();
        db.insert(media);
        Media saved=db.findById(media.getId(),Media.class);
        require(saved!=null && owner.equals(saved.getUserId()) && saved.getSize()==total
                && media.getFilename().equals(saved.getFilename()) && Objects.equals(parent,saved.getFolderId())
                && parts.equals(saved.documents().toList()));
        if(manifest==null) pending.add(queue(owner,stored.pointer()));
        else {
            var jobs=new ArrayList<Cleanup>();
            for(int i=0;i<count;i++) {
                var pointer=manifest.parts().get("p"+i);
                require(pointer!=null && pointer.getChatId()!=null && pointer.getMessageId()!=null);
                String id=UUID.randomUUID().toString();
                jobs.add(new Cleanup(id,owner,pointer.getChatId(),pointer.getMessageId()));
                pending.add(id);
            }
            db.insert(jobs,Cleanup.class);
            db.remove(manifest);
        }
        db.remove(stored);
    }
}
