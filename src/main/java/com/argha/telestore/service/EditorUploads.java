package com.argha.telestore.service;

import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.MediaType;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.EncryptedUploads.Upload;
import java.io.IOException;
import java.time.*;
import java.util.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class EditorUploads {
    public record Start(String fileId,String metadata,long size,String expectedMetadata,String channelKey) {}
    public record Ticket(String id) {}
    public record Access(String actor,String grant,String token) {}
    @Document("account_edits")
    record Job(@Id String id,String actor,String grant,String owner,String root,Start request,
               Instant expires,Map<String,Boolean> reads) {
        String namespace(){return "editor:"+id;}
        String upload(){return namespace()+":"+request.fileId();}
    }
    private final MongoTemplate db;
    private final AccountSharing sharing;
    private final DriveTransactions tx;
    private final EncryptedUploads uploads;
    private final TelegramService telegram;
    private final DriveConversions conversions;
    private final Clock clock;

    public EditorUploads(MongoTemplate db,AccountSharing sharing,DriveTransactions tx,EncryptedUploads uploads,
                         TelegramService telegram,DriveConversions conversions,Clock clock) {
        this.db=db;
        this.sharing=sharing;
        this.tx=tx;
        this.uploads=uploads;
        this.telegram=telegram;
        this.conversions=conversions;
        this.clock=clock;
    }

    private static void check(boolean valid) {
        if(!valid)throw new ResponseStatusException(CONFLICT);
    }
    private AccountSharing.Editor resolve(Access a,Start r) {
        return sharing.editor(a.actor(),a.token(),a.grant(),r.fileId(),r.expectedMetadata());
    }
    public Ticket start(Access a,Start r) {
        if(r.size()<0 || r.size()>(long)VaultChunks.CHUNK*VaultChunks.LIMIT || r.metadata()==null ||
                r.metadata().length()>8192)throw new ResponseStatusException(BAD_REQUEST);
        VaultSharing.encoded(r.metadata(),29,6144);
        if(r.expectedMetadata()==null)VaultSharing.encoded(r.channelKey(),60,60);
        else check(r.channelKey()==null && !r.metadata().equals(r.expectedMetadata()));
        return tx.write(()->{
            var scope=resolve(a,r);
            String id=UUID.randomUUID().toString().replace("-","");
            String root=scope.root()==null?null:scope.root().getId();
            var job=new Job(id,a.actor(),a.grant(),scope.owner(),root,r,clock.instant().plus(Duration.ofDays(1)),Map.of());
            db.insert(job);
            var entry=new VaultService.Entry(r.fileId(),r.channelKey(),r.metadata());
            var request=new EncryptedUploads.Start(scope.keyId(),root,entry,r.size());
            db.insert(new Upload(job.upload(),job.namespace(),request,Map.of(),Map.of()));
            return new Ticket(id);
        });
    }
    private Job owned(Access a,String id) {
        var job=db.findById(id,Job.class);
        if(job==null || !job.actor().equals(a.actor()) || !job.grant().equals(a.grant()))
            throw new ResponseStatusException(NOT_FOUND);
        return job;
    }
    private AccountSharing.Editor authorize(Access a,Job job) {
        check(job.expires().isAfter(clock.instant()));
        var scope=resolve(a,job.request());
        check(scope.owner().equals(job.owner()) && Objects.equals(job.root(),scope.root()==null?null:scope.root().getId()));
        return scope;
    }
    public void upload(Access a,String id,int part,MultipartFile body) throws IOException {
        var job=owned(a,id);
        authorize(a,job);
        uploads.upload(job.namespace(),job.request().fileId(),part,body);
    }
    public byte[] read(Access a,String id,int part) {
        var job=owned(a,id);
        authorize(a,job);
        long length=VaultChunks.length(job.request().size(),part);
        String key="p"+part;
        var q=query(where("_id").is(job.upload()));
        q.fields().include("parts."+key);
        var upload=db.findOne(q,Upload.class);
        check(upload!=null && upload.parts()!=null && upload.parts().containsKey(key));
        var remote=telegram.getFile(upload.parts().get(key).getFileId());
        var bytes=telegram.downloadFile(remote.getFilePath());
        if(bytes==null || bytes.length!=length)throw new ResponseStatusException(BAD_GATEWAY);
        db.updateFirst(query(where("_id").is(id)),new Update().set("reads."+key,true),Job.class);
        return bytes;
    }
    public void finish(Access a,String id) {
        tx.write(()->{
            var job=owned(a,id);
            var scope=authorize(a,job);
            var r=job.request();
            if(job.root()!=null)check(tx.touchParent(job.owner(),job.root()));
            var upload=db.findById(job.upload(),Upload.class);
            long count=Math.max(1,(r.size()+VaultChunks.CHUNK-1)/VaultChunks.CHUNK);
            check(upload!=null && upload.parts().size()==count && scope.keyId().equals(upload.request().keyId()));
            var parts=new ArrayList<TelegramMedia>();
            for(int i=0;i<count;i++) {
                String k="p"+i;
                check(Boolean.TRUE.equals(job.reads().get(k)) && upload.parts().get(k)!=null);
                parts.add(upload.parts().get(k));
            }
            if(scope.media()==null) {
                // The account holder can open the folder envelope independently of this grant.
                String wrapped="live."+job.root()+"."+scope.root().getEncryptedChannel()+"."+r.channelKey();
                var added=Media.builder().id(r.fileId()).userId(job.owner()).folderId(job.root())
                        .filename("Encrypted file").extension("").mimeType("application/octet-stream")
                        .mediaType(MediaType.OTHER).size(r.size()).additionalParts(parts)
                        .encryptedFolderKeys(Map.of(job.root(),r.channelKey()))
                        .encryption(new Media.Encryption(scope.keyId(),r.fileId(),r.metadata(),wrapped))
                        .versionAuthor(a.actor()).createdAt(clock.instant()).updatedAt(clock.instant()).build();
                db.insert(added);
                EncryptedHistory.fileEvent(db,clock.instant(),added,a.actor(),"UPLOADED");
            } else {
                var m=scope.media();
                EncryptedHistory.archive(db,m,clock.instant());
                m.setVersionCreated(clock.instant());
                m.setVersionAuthor(a.actor());
                m.setMedia(null);
                m.setAdditionalParts(parts);
                m.setEncryptedThumbnail(null);
                m.setSize(r.size());
                m.setUpdatedAt(clock.instant());
                m.setEncryption(new Media.Encryption(scope.keyId(),r.fileId(),r.metadata(),m.getEncryption().wrappedKey()));
                db.save(m);
                EncryptedHistory.fileEvent(db,clock.instant(),m,a.actor(),"REPLACED");
            }
            db.remove(upload);
            db.remove(job);
            return true;
        });
    }
    private void discard(Job job) {
        var staged=db.findById(job.upload(),Upload.class);
        if(staged!=null) {
            conversions.queue(job.owner(),List.copyOf(staged.parts().values()));
            db.remove(staged);
        }
        db.remove(job);
    }
    public void cancel(Access a,String id) {
        tx.write(()->{discard(owned(a,id));return true;});
    }
    @Scheduled(fixedDelay=3600000)
    public void expire() {
        for(var job:db.find(query(where("expires").lte(clock.instant())).limit(100),Job.class))
            tx.write(()->{
                var current=db.findById(job.id(),Job.class);
                if(current!=null)discard(current);
                return true;
            });
    }
}
