package com.argha.telestore.service;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.VaultService.Entry;
import com.argha.telestore.service.VaultService.Stored;
import com.argha.telestore.service.impl.TelegramServiceImpl;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class VaultMoves {
    private final MongoTemplate db;
    private final DriveTransactions transactions;
    private final VaultService vault;
    private final VaultChunks chunks;
    private final TelegramServiceImpl telegram;
    private final Clock clock;

    public VaultMoves(MongoTemplate db, DriveTransactions transactions, VaultService vault,
            VaultChunks chunks, TelegramServiceImpl telegram, Clock clock) {
        this.db=db;
        this.transactions=transactions;
        this.vault=vault;
        this.chunks=chunks;
        this.telegram=telegram;
        this.clock=clock;
    }

    @jakarta.annotation.PostConstruct
    void indexes() {
        db.indexOps(Transfer.class).createIndex(new Index().on("owner",Sort.Direction.ASC).on("batch",Sort.Direction.ASC));
        db.indexOps(Cleanup.class).createIndex(new Index().on("owner",Sort.Direction.ASC));
        db.indexOps(Directory.class).createIndex(new Index().on("owner",Sort.Direction.ASC));
    }

    public record Selection(List<String> files,List<String> folders) {}
    public record Source(String id,String parent,String name,String type,long size,String revision) {}
    public record Branch(String id,String parent,String name) {}
    public record Plan(List<Source> files,List<Branch> folders) {}
    public record Label(String source,String folderId,String titleBox) {}
    public record Commit(String vaultId,String batch,List<Label> labels) {}
    public record VaultFolder(String folderId,String parent,String titleBox,List<String> files) {}
    public record Resume(String batch,Selection selection) {}
    public record State(List<VaultFolder> folders,List<String> pending,Resume resume) {}
    public record Begin(String vaultId,String batch,Selection selection,Plan plan) {}
    public record Ready(Entry entry,List<Integer> received,List<Integer> verified) {}
    public record Digest(String digest) {}
    @Document("vault_move_batches")
    record Batch(@Id String owner,String batch,String vaultId,Selection selection,Plan plan) {}
    @Document("vault_move_transfers")
    record Transfer(@Id String id,String owner,String batch,Source source,List<String> refs,
                    Entry entry,Map<String,String> hashes,Map<String,Boolean> reads,Map<String,Boolean> verified) {}
    @Document("vault_directories")
    record Directory(@Id String id,String owner,VaultFolder folder) {}
    @Document("vault_move_cleanup")
    record Cleanup(@Id String id,String owner,Long chatId,Long messageId) {}
    private record Snapshot(Plan plan,List<Media> originals) {}

    private static String digest(byte[] input) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static Query active(String owner) {
        return query(where("userId").is(owner).and("trashId").is(null));
    }
    private static void require(boolean condition) {
        if(!condition)throw new ResponseStatusException(CONFLICT);
    }
    private static Source source(Media file) {
        require(file.getEncryption()==null);
        var p=file.getMedia();
        boolean empty=Long.valueOf(0).equals(file.getSize()) && p==null;
        require(empty || (p!=null && p.getChatId()!=null && p.getMessageId()!=null && p.getFileId()!=null));
        var version=empty?"empty":file.documents().map(d->List.of(d.getChatId(),d.getMessageId(),d.getFileId()))
                .toList().toString();
        return new Source(file.getId(),file.getFolderId(),file.getFilename(),file.getMimeType(),
                file.getSize(),digest(version.getBytes(StandardCharsets.UTF_8)));
    }
    public Plan plan(String owner, Selection selection) {
        return snapshot(owner,selection).plan();
    }
    private Snapshot snapshot(String owner,Selection selection) {
        require(selection!=null && selection.files()!=null && selection.folders()!=null
                && (!selection.files().isEmpty() || !selection.folders().isEmpty()));
        var roots=new HashSet<>(selection.folders());
        var ids=new HashSet<String>();
        var folders=new ArrayList<Branch>();
        if(!roots.isEmpty()){
            var children=new HashMap<String,List<Folder>>();
            var byId=new HashMap<String,Folder>();
            for(var f:db.find(active(owner),Folder.class)){
                children.computeIfAbsent(f.getParentFolderId(),k->new ArrayList<>()).add(f);
                byId.put(f.getId(),f);
            }
            require(byId.keySet().containsAll(roots));
            var queue=new ArrayDeque<>(roots);
            while(!queue.isEmpty()){
                String id=queue.remove();
                if(!ids.add(id))continue;
                Folder f=byId.get(id);
                folders.add(new Branch(id,f.getParentFolderId(),f.getName()));
                for(var child:children.getOrDefault(id,List.of()))queue.add(child.getId());
            }
        }
        var match=active(owner).addCriteria(new org.springframework.data.mongodb.core.query.Criteria()
                .orOperator(where("_id").in(selection.files()),where("folderId").in(ids)));
        var files=db.find(match,Media.class);
        require(files.stream().map(Media::getId).toList().containsAll(selection.files()));
        folders.sort(Comparator.comparing(Branch::id));
        return new Snapshot(new Plan(files.stream().map(VaultMoves::source)
                .sorted(Comparator.comparing(Source::id)).toList(),folders),files);
    }

    private Batch batch(String owner,String id) {
        var b=db.findById(owner,Batch.class);
        require(b!=null && b.batch().equals(id));
        return b;
    }

    public void begin(String owner,Begin request) {
        var settings=vault.settings(owner);
        require(settings!=null && settings.vaultId().equals(request.vaultId()) && VaultService.validId(request.batch()));
        var plan=plan(owner,request.selection());
        require(plan.equals(request.plan()));
        var expected=new Batch(owner,request.batch(),request.vaultId(),request.selection(),plan);
        var existing=db.findById(owner,Batch.class);
        if(existing==null) db.insert(expected);
        else require(existing.equals(expected));
    }

    private String key(String owner,String batch,String file) {
        require(VaultService.validId(batch) && file!=null && file.matches("[a-zA-Z0-9_-]+"));
        return owner+":"+batch+":"+file;
    }

    public Ready prepare(String owner,String id,String file,Entry proposed) {
        return transactions.write(()->{
            var batch=batch(owner,id);
            var source=batch.plan().files().stream().filter(f->file.equals(f.id())).findFirst()
                    .orElseThrow(()->new ResponseStatusException(NOT_FOUND));
            String key=key(owner,id,file);
            var t=db.findById(key,Transfer.class);
            if(t==null) {
                var media=db.findOne(active(owner).addCriteria(where("_id").is(file)),Media.class);
                require(media!=null && source.equals(source(media)) && VaultService.validId(proposed.fileId()));
                var refs=media.documents().map(TelegramMedia::getFileId).toList();
                require(refs.size()<=1 || refs.size()==count(source.size()));
                require(!db.exists(query(where("_id").is(owner+":"+proposed.fileId())),VaultChunks.Manifest.class));
                // Serialize creation with cancellation even when two tabs resume together.
                require(db.updateFirst(query(where("_id").is(owner).and("batch").is(id)),
                        new Update().inc("started",1),Batch.class).getMatchedCount()==1);
                t=new Transfer(key,owner,id,source,refs,proposed,Map.of(),Map.of(),Map.of());
                db.insert(t);
                chunks.start(owner,new VaultChunks.Start(batch.vaultId(),proposed,source.size()));
                db.updateFirst(query(where("_id").is(owner+":"+proposed.fileId())),
                        new Update().set("movement",id),VaultChunks.Manifest.class);
            }
            require(t.source().equals(source));
            var m=db.findById(owner+":"+t.entry().fileId(),VaultChunks.Manifest.class);
            require(m!=null && m.entry().equals(t.entry()) && m.size()==source.size() && !m.sealed());
            return new Ready(m.entry(),indices(m.parts()),indices(t.verified()));
        });
    }

    private static int count(long size) {
        return (int)Math.max(1,(size+VaultChunks.CHUNK-1)/VaultChunks.CHUNK);
    }
    private static List<Integer> indices(Map<String,?> parts) {
        return parts.keySet().stream().map(k->Integer.parseInt(k.substring(1))).sorted().toList();
    }

    private Transfer part(String owner,String batch,String file,int i) {
        require(i>=0 && i<VaultChunks.LIMIT);
        var q=query(where("_id").is(key(owner,batch,file)).and("owner").is(owner));
        q.fields().include("owner","batch","source","entry","hashes.p"+i,"reads.p"+i,"verified.p"+i)
                .slice("refs",i,1);
        var t=db.findOne(q,Transfer.class);
        require(t!=null && i<count(t.source().size()));
        return t;
    }

    // For multi-document Drive files each Telegram document is already a vault-sized part.
    // Legacy single documents are read through a bounded byte range instead.
    public byte[] original(String owner,String batch,String file,int i) {
        var t=part(owner,batch,file,i);
        int length=(int)VaultChunks.length(t.source().size(),i)-28;
        var q=active(owner).addCriteria(where("_id").is(file).and("size").is(t.source().size()));
        q.fields().include("media","size").slice("additionalParts",Math.max(0,i-1),1);
        Media media=db.findOne(q,Media.class);
        require(media!=null);
        boolean split=media.getAdditionalParts()!=null && !media.getAdditionalParts().isEmpty();
        if(!split && i>0) {
            // An empty slice may also mean the last part disappeared. Never fall back to a different file.
            require(t.refs().isEmpty());
        }
        byte[] bytes=new byte[0];
        if(length>0) {
            var p=split && i>0 ? media.getAdditionalParts().getFirst() : media.getMedia();
            require(p!=null);
            if(!t.refs().isEmpty()) require(p.getFileId().equals(t.refs().getFirst()));
            else require(!split && i>0 && db.exists(query(where("_id").is(t.id())
                    .and("refs.0").is(p.getFileId()).and("refs.1").exists(false)),Transfer.class));
            String path;
            try { path=telegram.getFile(p.getFileId()).getFilePath(); }
            catch(org.springframework.web.client.HttpClientErrorException.BadRequest ex) {
                if(!split && t.source().size()>20_000_000) throw new ResponseStatusException(CONTENT_TOO_LARGE);
                throw ex;
            }
            bytes=telegram.downloadPart(path,split?0L:(long)i*VaultChunks.CHUNK,length,split?length:t.source().size());
        }
        require(bytes!=null && bytes.length==length);
        String hash=digest(bytes),field="hashes.p"+i;
        var match=query(where("_id").is(t.id()).and(field).in(Arrays.asList(null,hash)));
        require(db.updateFirst(match,new Update().set(field,hash),Transfer.class).getMatchedCount()==1);
        return bytes;
    }

    public byte[] read(String owner,String batch,String file,int i) {
        var t=part(owner,batch,file,i);
        require(t.hashes()!=null && t.hashes().containsKey("p"+i));
        var data=chunks.readMove(owner,t.entry().fileId(),i,batch);
        require(db.updateFirst(query(where("_id").is(t.id())),new Update().set("reads.p"+i,true),
                Transfer.class).getMatchedCount()==1);
        return data;
    }

    public void verify(String owner,String batch,String file,int i,Digest proof) {
        require(i>=0 && i<VaultChunks.LIMIT && proof.digest()!=null && proof.digest().matches("[0-9a-f]{64}"));
        var q=query(where("_id").is(key(owner,batch,file)).and("owner").is(owner)
                .and("reads.p"+i).is(true).and("hashes.p"+i).is(proof.digest()));
        require(db.updateFirst(q,new Update().set("verified.p"+i,true),Transfer.class).getMatchedCount()==1);
    }

    public List<String> cancel(String owner,String id) {
        return transactions.write(()->{
            batch(owner,id);
            var jobs=new ArrayList<Cleanup>();
            var q=query(where("owner").is(owner).and("batch").is(id));
            for(var t:db.find(q,Transfer.class)){
                var m=db.findAndRemove(query(where("_id").is(owner+":"+t.entry().fileId())
                        .and("movement").is(id).and("sealed").is(false)),VaultChunks.Manifest.class);
                if(m!=null) for(var p:m.parts().values()) jobs.add(job(owner,p));
            }
            db.remove(q,Transfer.class);
            db.remove(query(where("_id").is(owner).and("batch").is(id)),Batch.class);
            return saveJobs(jobs);
        });
    }

    private Cleanup job(String owner,TelegramMedia p) {
        return new Cleanup(UUID.randomUUID().toString(),owner,p.getChatId(),p.getMessageId());
    }
    private List<String> saveJobs(List<Cleanup> jobs) {
        if(!jobs.isEmpty()) db.insert(jobs,Cleanup.class);
        return jobs.stream().map(Cleanup::id).toList();
    }

    public State state(String owner) {
        var b=db.findById(owner,Batch.class);
        return new State(db.find(query(where("owner").is(owner)),Directory.class).stream().map(Directory::folder).toList(),
                db.find(query(where("owner").is(owner).and("_id").not().regex("^drive-")),Cleanup.class).stream().map(Cleanup::id).toList(),
                b==null?null:new Resume(b.batch(),b.selection()));
    }

    public List<String> commit(String owner,Commit request) {
        return transactions.write(()->finish(owner,request));
    }

    private List<String> finish(String owner,Commit request) {
        var settings=vault.settings(owner);
        require(settings!=null && settings.vaultId().equals(request.vaultId()));
        Batch b=batch(owner,request.batch());
        require(b.vaultId().equals(request.vaultId()));
        Snapshot snapshot=snapshot(owner,b.selection());
        Plan plan=snapshot.plan();
        require(plan.equals(b.plan()) && request.labels().size()==plan.folders().size());
        var proofs=new HashMap<String,String>();
        for(Source file:plan.files()){
            var t=db.findById(key(owner,b.batch(),file.id()),Transfer.class);
            require(t!=null && t.source().equals(file) && owner.equals(t.owner()));
            int count=count(file.size());
            require(t.verified().size()==count);
            for(int i=0;i<count;i++) require(Boolean.TRUE.equals(t.verified().get("p"+i)));
            String dest=t.entry().fileId();
            require(t.entry().equals(chunks.finishMove(owner,dest,b.batch())));
            var stored=db.findById(owner+":"+dest,Stored.class);
            require(stored!=null && owner.equals(stored.owner()) && stored.entry().equals(t.entry()) && stored.pointer()==null);
            proofs.put(file.id(),dest);
        }
        var labels=new HashMap<String,Label>();
        for(Label l:request.labels()){
            require(VaultService.validId(l.folderId()) && l.titleBox()!=null && l.titleBox().length()<=8192
                    && Base64.getDecoder().decode(l.titleBox()).length>28);
            labels.put(l.source(),l);
        }
        var children=new HashMap<String,List<String>>();
        for(Source file:plan.files())
            children.computeIfAbsent(file.parent(),k->new ArrayList<>()).add(proofs.get(file.id()));
        for(Branch folder:plan.folders()){
            var label=labels.get(folder.id());
            require(label!=null);
            var parent=labels.get(folder.parent());
            var directory=new VaultFolder(label.folderId(),parent==null?null:parent.folderId(),
                    label.titleBox(),children.getOrDefault(folder.id(),List.of()));
            var record=new Directory(owner+":"+label.folderId(),owner,directory);
            db.insert(record);
            require(record.equals(db.findById(record.id(),Directory.class)));
        }
        var jobs=new ArrayList<Cleanup>();
        for(var media:snapshot.originals()) media.documents().forEach(p->jobs.add(job(owner,p)));
        db.remove(query(where("owner").is(owner).and("batch").is(b.batch())),Transfer.class);
        db.remove(b);
        if(!proofs.isEmpty())require(db.remove(active(owner).addCriteria(where("_id").in(proofs.keySet())),
                Media.class).getDeletedCount()==plan.files().size());
        if(!labels.isEmpty())require(db.remove(active(owner).addCriteria(where("_id").in(labels.keySet())),
                Folder.class).getDeletedCount()==plan.folders().size());
        return saveJobs(jobs);
    }

    // Only a committed move can create one of these records. Never trust chat/message IDs from a client.
    public boolean cleanup(String owner,String id) {
        var q=query(where("_id").is(id).and("owner").is(owner));
        var item=db.findOne(q,Cleanup.class);
        if(item==null)throw new ResponseStatusException(NOT_FOUND);
        if(db.exists(query(where("media.chatId").is(item.chatId()).and("media.messageId").is(item.messageId())),
                Media.class))return false;
        if(db.exists(query(where("additionalParts").elemMatch(where("chatId").is(item.chatId())
                .and("messageId").is(item.messageId()))),Media.class))return false;
        if(!telegram.deleteOriginal(item.chatId(),item.messageId()))return false;
        db.remove(q,Cleanup.class);
        return true;
    }
}
