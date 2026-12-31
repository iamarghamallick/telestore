package com.argha.telestore.service;

import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.MediaType;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.VaultService.Entry;
import java.io.IOException;
import java.time.Clock;
import java.util.*;
import java.util.stream.IntStream;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class EncryptedUploads {
    private final MongoTemplate db;
    private final TelegramService telegram;
    private final AccountEncryptionService accounts;
    private final DriveTransactions transactions;
    private final Clock clock;

    public EncryptedUploads(MongoTemplate db, TelegramService telegram, AccountEncryptionService accounts,
            DriveTransactions transactions, Clock clock) {
        this.db=db;
        this.telegram=telegram;
        this.accounts=accounts;
        this.transactions=transactions;
        this.clock=clock;
    }

    public record Start(String keyId, String folderId, Entry entry, long size) {}
    public record Progress(Entry entry, long size, String folderId, List<Integer> received, boolean complete) {}
    @Document("account_uploads")
    record Upload(@Id String id, String owner, Start request,
                  Map<String,TelegramMedia> parts, Map<String,Long> leases) {}

    private static int count(long size) {
        return (int)Math.max(1,(size+VaultChunks.CHUNK-1)/VaultChunks.CHUNK);
    }

    private static String key(String owner,String file) {
        if(!VaultService.validId(file)) throw new ResponseStatusException(BAD_REQUEST);
        return owner+":"+file;
    }

    static void validate(Entry e) {
        if(e==null || e.wrappedKey()==null || e.wrappedKey().length()!=80
                || e.metadata()==null || e.metadata().length()>8192)
            throw new ResponseStatusException(BAD_REQUEST);
        try {
            if(Base64.getDecoder().decode(e.wrappedKey()).length!=60
                    || Base64.getDecoder().decode(e.metadata()).length<=28)
                throw new ResponseStatusException(BAD_REQUEST);
        } catch(IllegalArgumentException ex) { throw new ResponseStatusException(BAD_REQUEST); }
    }

    private static Progress progress(Upload upload) {
        var r=upload.request();
        return new Progress(r.entry(),r.size(),r.folderId(),upload.parts().keySet().stream()
                .map(k->Integer.parseInt(k.substring(1))).sorted().toList(),false);
    }

    public List<Progress> pending(String owner) {
        return db.find(query(where("owner").is(owner)),Upload.class).stream().map(EncryptedUploads::progress).toList();
    }

    private Media saved(String owner,String file) {
        return db.findOne(query(where("_id").is(file).and("userId").is(owner)
                .and("encryption.fileId").is(file)),Media.class);
    }
    private static Entry entry(Media saved) {
        var e=saved.getEncryption();
        return new Entry(e.fileId(),e.wrappedKey(),e.metadata());
    }

    public Progress start(String owner,Start r) {
        validate(r.entry());
        if(r.size()<0 || r.size()>(long)VaultChunks.CHUNK*VaultChunks.LIMIT)
            throw new ResponseStatusException(BAD_REQUEST);
        var settings=accounts.settings(owner);
        if(settings==null || !settings.keyId().equals(r.keyId())) throw new ResponseStatusException(CONFLICT);
        String file=r.entry().fileId(), id=key(owner,file);
        var existing=db.findById(id,Upload.class);
        if(existing!=null) {
            if(!r.equals(existing.request())) throw new ResponseStatusException(CONFLICT);
            return progress(existing);
        }
        // A lost completion response must not create another Telegram copy.
        var done=saved(owner,file);
        if(done!=null) {
            if(!r.entry().equals(entry(done)) || done.getSize()!=r.size()) throw new ResponseStatusException(CONFLICT);
            return new Progress(r.entry(),r.size(),done.getFolderId(),
                    IntStream.range(0,count(r.size())).boxed().toList(),true);
        }
        if(r.folderId()!=null && !db.exists(query(where("_id").is(r.folderId()).and("userId").is(owner)
                .and("trashId").is(null)),com.argha.telestore.entity.Folder.class))
            throw new ResponseStatusException(NOT_FOUND);
        return progress(db.insert(new Upload(id,owner,r,Map.of(),Map.of())));
    }

    public void upload(String owner,String file,int index,MultipartFile body) throws IOException {
        String id=key(owner,file);
        if(index<0 || index>=VaultChunks.LIMIT || !"vault.enc".equals(body.getOriginalFilename())
                || !"application/octet-stream".equals(body.getContentType()))
            throw new ResponseStatusException(BAD_REQUEST);
        String k="p"+index;
        var q=query(where("_id").is(id).and("owner").is(owner));
        q.fields().include("owner","request","parts."+k);
        var upload=db.findOne(q,Upload.class);
        if(upload==null) throw new ResponseStatusException(NOT_FOUND);
        if(body.getSize()!=VaultChunks.length(upload.request().size(),index))
            throw new ResponseStatusException(BAD_REQUEST);
        if(upload.parts()!=null && upload.parts().containsKey(k)) return;
        String lease="leases."+k;
        long now=clock.millis();
        var available=where("_id").is(id).and("parts."+k).exists(false)
                .orOperator(where(lease).exists(false),where(lease).lt(now-300_000));
        if(db.updateFirst(query(available),new Update().set(lease,now),Upload.class).getMatchedCount()!=1)
            throw new ResponseStatusException(CONFLICT);
        var claimed=query(where("_id").is(id).and(lease).is(now));
        TelegramMedia pointer;
        try {
            pointer=telegram.uploadDocument(body);
        } catch(IOException | RuntimeException ex) {
            db.updateFirst(claimed,new Update().unset(lease),Upload.class);
            throw ex;
        }
        if(db.updateFirst(claimed,new Update().set("parts."+k,pointer).unset(lease),Upload.class)
                .getMatchedCount()!=1) {
            cleanup(List.of(pointer));
            throw new ResponseStatusException(CONFLICT);
        }
    }

    public Entry finish(String owner,String file) {
        String id=key(owner,file);
        return transactions.write(()->{
            var upload=db.findById(id,Upload.class);
            if(upload==null) {
                var done=saved(owner,file);
                if(done==null) throw new ResponseStatusException(NOT_FOUND);
                return entry(done);
            }
            var r=upload.request();
            var e=r.entry();
            var settings=accounts.settings(owner);
            if(!owner.equals(upload.owner()) || settings==null || !settings.keyId().equals(r.keyId())
                    || upload.parts().size()!=count(r.size())) throw new ResponseStatusException(CONFLICT);
            var parts=new ArrayList<TelegramMedia>();
            for(int i=0;i<count(r.size());i++) {
                var part=upload.parts().get("p"+i);
                if(part==null) throw new ResponseStatusException(CONFLICT);
                parts.add(part);
            }
            if(!transactions.touchParent(owner,r.folderId())) throw new ResponseStatusException(CONFLICT);
            // Keep every pointer in the JSON-hidden list, including the first part.
            var media=Media.builder().id(file).userId(owner).folderId(r.folderId())
                    .filename("Encrypted file").extension("").mimeType("application/octet-stream")
                    .mediaType(MediaType.OTHER).size(r.size()).additionalParts(parts)
                    .encryption(new Media.Encryption(r.keyId(),file,e.metadata(),e.wrappedKey()))
                    .createdAt(clock.instant()).updatedAt(clock.instant()).build();
            db.insert(media);
            db.remove(upload);
            return e;
        });
    }

    // Legacy Mongo ObjectIds use 24 hex digits. Preserve their Drive IDs across conversions.
    static String cryptoId(String file) {
        if(file!=null && file.matches("[0-9a-f]{24}")) return file+"00000000";
        if(!VaultService.validId(file)) throw new ResponseStatusException(BAD_REQUEST);
        return file;
    }

    private Query readable(String owner,String file) {
        return query(where("_id").is(file).and("userId").is(owner).and("trashId").is(null)
                .and("encryption.fileId").is(cryptoId(file)));
    }

    public static final int MAX_THUMBNAIL = 2_000_000;

    public byte[] thumbnail(String owner,String file) {
        Query q=readable(owner,file);
        q.fields().include("encryptedThumbnail");
        var item=db.findOne(q,Media.class);
        if(item==null) throw new ResponseStatusException(NOT_FOUND);
        return item.getEncryptedThumbnail();
    }

    public void saveThumbnail(String owner,String file,byte[] encrypted) {
        if(encrypted.length<=28 || encrypted.length>MAX_THUMBNAIL)
            throw new ResponseStatusException(BAD_REQUEST);
        var result=db.updateFirst(readable(owner,file),new Update().set("encryptedThumbnail",encrypted),Media.class);
        if(result.getMatchedCount()!=1) throw new ResponseStatusException(NOT_FOUND);
    }

    public byte[] download(String owner,String file,int index) {
        return readPart(readable(owner,file),index);
    }

    // The sharing path supplies a grant-constrained query for every part, including seeks.
    byte[] readPart(Query q,int index) {
        if(index<0 || index>=VaultChunks.LIMIT) throw new ResponseStatusException(BAD_REQUEST);
        q.fields().include("size").slice("additionalParts",index,1);
        var item=db.findOne(q,Media.class);
        if(item==null || item.getAdditionalParts()==null || item.getAdditionalParts().isEmpty())
            throw new ResponseStatusException(NOT_FOUND);
        long expected=VaultChunks.length(item.getSize(),index);
        var remote=telegram.getFile(item.getAdditionalParts().getFirst().getFileId());
        byte[] bytes=telegram.downloadFile(remote.getFilePath());
        if(bytes==null || bytes.length!=expected) throw new ResponseStatusException(BAD_GATEWAY);
        return bytes;
    }

    public void cancel(String owner,String file) {
        var upload=db.findAndRemove(query(where("_id").is(key(owner,file)).and("owner").is(owner)),Upload.class);
        if(upload==null) throw new ResponseStatusException(NOT_FOUND);
        cleanup(upload.parts().values());
    }

    private void cleanup(Collection<TelegramMedia> parts) {
        telegram.removeMessages(parts.stream().map(p->Media.builder().media(p).build()).toList());
    }
}
