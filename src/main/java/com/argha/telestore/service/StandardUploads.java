package com.argha.telestore.service;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.impl.MediaServiceImpl;
import com.argha.telestore.service.impl.TelegramServiceImpl;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class StandardUploads {
    public record Start(String id,String name,String type,long size,String folderId,String fingerprint) {}
    public record Progress(Start request,List<Integer> received,boolean complete) {}
    record Part(TelegramMedia pointer,byte[] digest) {}
    record Lease(String token,Instant until) {}
    @Document("standard_uploads")
    record Job(@Id String id,String owner,Start request,Map<String,Part> parts,
               Map<String,Lease> leases,Instant touched) {}

    static final int CHUNK=VaultChunks.CHUNK;
    static final long MAX=(long)CHUNK*VaultChunks.LIMIT;
    private final MongoTemplate db;
    private final TelegramServiceImpl telegram;
    private final DriveTransactions transactions;
    private final Clock clock;

    public StandardUploads(MongoTemplate db,TelegramServiceImpl telegram,DriveTransactions transactions,Clock clock) {
        this.db=db;
        this.telegram=telegram;
        this.transactions=transactions;
        this.clock=clock;
    }
    @jakarta.annotation.PostConstruct
    void indexes() {
        for(String field:List.of("owner","touched"))
            db.indexOps(Job.class).createIndex(new Index().on(field,Sort.Direction.ASC));
    }
    private static void require(boolean ok) {
        if(!ok)throw new ResponseStatusException(BAD_REQUEST);
    }
    private static String key(String owner,String id) {
        require(VaultService.validId(id));
        return owner+":"+id;
    }
    private static Query owned(String owner,String id) {
        return query(where("_id").is(key(owner,id)).and("owner").is(owner));
    }
    static MessageDigest sha256() {
        try{return MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException ex){throw new IllegalStateException(ex);}
    }
    static int count(long size){return (int)((size+CHUNK-1)/CHUNK);}
    static int length(long size,int index) {
        require(index>=0 && index<count(size));
        return (int)Math.min(CHUNK,size-(long)index*CHUNK);
    }
    static void validate(Start r) {
        require(r.size()>CHUNK && r.size()<=MAX && r.name()!=null && !r.name().isBlank()
                && r.name().length()<=512 && !r.name().matches("(?s).*[\\p{Cntrl}/\\\\].*")
                && r.type()!=null && r.type().length()<=255 && !r.type().matches("(?s).*\\p{Cntrl}.*")
                && r.fingerprint()!=null && r.fingerprint().matches("[0-9a-f]{64}"));
        try {
            if(!org.springframework.http.MediaType.parseMediaType(r.type()).isConcrete())require(false);
        }catch(IllegalArgumentException invalid){throw new ResponseStatusException(BAD_REQUEST);}
    }
    private static Progress progress(Job job) {
        return new Progress(job.request(),job.parts().keySet().stream()
                .map(k->Integer.parseInt(k.substring(1))).sorted().toList(),false);
    }
    public List<Progress> pending(String owner) {
        var q=query(where("owner").is(owner));
        q.fields().exclude("leases");
        return db.find(q,Job.class).stream().map(StandardUploads::progress).toList();
    }
    private boolean completed(String owner,String id) {
        return db.exists(query(where("_id").is(id).and("userId").is(owner)
                .and("standardUpload").is(true)),Media.class);
    }
    public Progress start(String owner,Start r) {
        validate(r);
        String id=key(owner,r.id());
        var current=db.findOne(owned(owner,r.id()),Job.class);
        if(current!=null) {
            if(!r.equals(current.request()))throw new ResponseStatusException(CONFLICT);
            db.updateFirst(owned(owner,r.id()),new Update().set("touched",clock.instant()),Job.class);
            return progress(current);
        }
        if(completed(owner,r.id()))return new Progress(r,List.of(),true);
        if(r.folderId()!=null && !db.exists(query(where("_id").is(r.folderId()).and("userId").is(owner)
                .and("trashId").is(null)),Folder.class))throw new ResponseStatusException(NOT_FOUND);
        var job=new Job(id,owner,r,Map.of(),Map.of(),clock.instant());
        try {db.insert(job);} catch(DuplicateKeyException e){throw new ResponseStatusException(CONFLICT);}
        return progress(job);
    }

    public void part(String owner,String id,int index,MultipartFile body) throws IOException {
        require(index>=0 && index<VaultChunks.LIMIT && body.getSize()>0 && body.getSize()<=CHUNK);
        String k="p"+index, field="parts."+k, lease="leases."+k;
        var q=owned(owner,id);
        q.fields().include("request",field);
        var job=db.findOne(q,Job.class);
        if(job==null)throw new ResponseStatusException(NOT_FOUND);
        require(body.getSize()==length(job.request().size(),index));
        byte[] bytes=body.getBytes();
        require(bytes.length==body.getSize());
        var digest=sha256().digest(bytes);
        var prior=job.parts()==null?null:job.parts().get(k);
        if(prior!=null) {
            if(!Arrays.equals(prior.digest(),digest))throw new ResponseStatusException(CONFLICT);
            return;
        }
        var now=clock.instant();
        String token=UUID.randomUUID().toString();
        var available=owned(owner,id).addCriteria(where(field).exists(false).and("request.fingerprint")
                .is(job.request().fingerprint()).orOperator(where(lease).exists(false),where(lease+".until").lte(now)));
        if(db.updateFirst(available,new Update().set(lease,new Lease(token,now.plusSeconds(300)))
                .set("touched",now),Job.class).getMatchedCount()!=1)throw new ResponseStatusException(CONFLICT);
        var claimed=owned(owner,id).addCriteria(where(lease+".token").is(token));
        TelegramMedia pointer;
        try {pointer=telegram.uploadBytes("drive.bin",bytes);}
        catch(RuntimeException ex) {
            db.updateFirst(claimed,new Update().unset(lease),Job.class);
            throw ex;
        }
        if(db.updateFirst(claimed,new Update().set(field,new Part(pointer,digest)).unset(lease)
                .set("touched",clock.instant()),Job.class).getMatchedCount()!=1) {
            telegram.removeMessages(List.of(Media.builder().media(pointer).build()));
            throw new ResponseStatusException(CONFLICT);
        }
    }

    static List<TelegramMedia> ordered(Job job) {
        var r=job.request();
        var hash=sha256();
        var parts=new ArrayList<TelegramMedia>();
        for(int i=0;i<count(r.size());i++) {
            var part=job.parts().get("p"+i);
            if(part==null || part.pointer()==null)throw new ResponseStatusException(CONFLICT);
            hash.update(part.digest());
            parts.add(part.pointer());
        }
        if(!HexFormat.of().formatHex(hash.digest()).equals(r.fingerprint()))
            throw new ResponseStatusException(CONFLICT);
        return parts;
    }
    public void finish(String owner,String id) {
        transactions.write(()->{
            var job=db.findOne(owned(owner,id),Job.class);
            if(job==null) {
                if(completed(owner,id))return true;
                throw new ResponseStatusException(NOT_FOUND);
            }
            var r=job.request();
            var parts=ordered(job);
            if(!transactions.touchParent(owner,r.folderId()))throw new ResponseStatusException(NOT_FOUND);
            var now=clock.instant();
            db.insert(Media.builder().id(id).userId(owner).standardUpload(true).folderId(r.folderId())
                    .filename(r.name()).extension(MediaServiceImpl.getExtension(r.name())).mimeType(r.type())
                    .mediaType(MediaServiceImpl.determineMediaType(r.type())).size(r.size())
                    .media(parts.getFirst()).additionalParts(List.copyOf(parts.subList(1,parts.size())))
                    .createdAt(now).updatedAt(now).build());
            db.remove(job);
            return true;
        });
    }
    private void discard(Query q) {
        var job=db.findAndRemove(q,Job.class);
        if(job!=null)telegram.removeMessages(job.parts().values().stream()
                .map(p->Media.builder().media(p.pointer()).build()).toList());
    }
    public void cancel(String owner,String id){discard(owned(owner,id));}
    @Scheduled(fixedDelay=3600000)
    public void expire() {
        var cutoff=clock.instant().minus(Duration.ofDays(7));
        var stale=query(where("touched").lt(cutoff)).limit(100);
        stale.fields().include("_id");
        for(var job:db.find(stale,Job.class))
            discard(query(where("_id").is(job.id()).and("touched").lt(cutoff)));
    }
}
