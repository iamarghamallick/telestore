package com.argha.telestore.service;

import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.VaultService.Entry;
import com.argha.telestore.service.VaultService.Stored;
import java.io.IOException;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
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
public class VaultChunks {
    public static final int CHUNK = 4 * 1024 * 1024;
    static final int LIMIT = 16384;
    private final MongoTemplate db;
    private final VaultService vault;
    private final TelegramService telegram;

    public VaultChunks(MongoTemplate db, VaultService vault, TelegramService telegram) {
        this.db = db;
        this.vault = vault;
        this.telegram = telegram;
    }

    public record Start(String vaultId, Entry entry, long size) {}
    public record Progress(Entry entry, long size, List<Integer> received, boolean complete) {}
    // Keep the pointer map outside the vault listing. Only completed entries appear in Stored.
    @Document("vault_uploads")
    record Manifest(@Id String id, String owner, Entry entry, long size, int count,
                    Map<String,TelegramMedia> parts, Map<String,Long> leases, int received,
                    boolean sealed, boolean complete) {}

    private static String key(String owner,String file) {
        if (!VaultService.validId(file)) throw new ResponseStatusException(BAD_REQUEST);
        return owner + ":" + file;
    }

    private static Progress progress(Manifest m) {
        return new Progress(m.entry(),m.size(),m.parts().keySet().stream()
                .map(k -> Integer.parseInt(k.substring(1))).sorted().toList(),m.complete());
    }

    public List<Progress> pending(String owner) {
        return db.find(query(where("owner").is(owner).and("complete").is(false).and("movement").exists(false)),Manifest.class)
                .stream().map(VaultChunks::progress).toList();
    }

    public Progress start(String owner, Start request) {
        Entry entry = request.entry();
        long size = request.size();
        if (entry == null || size < 0 || size > (long)CHUNK * LIMIT)
            throw new ResponseStatusException(BAD_REQUEST);
        String id = key(owner,entry.fileId());
        vault.validateEntry(owner,request.vaultId(),entry);
        var existing = db.findById(id, Manifest.class);
        if (existing != null) {
            if (!entry.equals(existing.entry()) || size != existing.size())
                throw new ResponseStatusException(CONFLICT);
            return progress(existing);
        }
        if (db.exists(query(where("_id").is(id)),Stored.class)) throw new ResponseStatusException(CONFLICT);
        int count = (int)Math.max(1,(size+CHUNK-1)/CHUNK);
        return progress(db.insert(new Manifest(id,owner,entry,size,count,Map.of(),Map.of(),0,false,false)));
    }

    static long length(long size,int index) {
        if (index < 0 || index >= Math.max(1,(size+CHUNK-1)/CHUNK))
            throw new ResponseStatusException(BAD_REQUEST);
        return Math.min(CHUNK,size-(long)index*CHUNK)+28;
    }

    private Manifest part(String id,int index) {
        if (index<0 || index>=LIMIT) throw new ResponseStatusException(BAD_REQUEST);
        var q=query(where("_id").is(id));
        // Project all primitive constructor arguments, without loading other Telegram pointers.
        q.fields().include("owner","size","count","received","sealed","complete","parts.p"+index);
        var m=db.findOne(q,Manifest.class);
        if(m==null) throw new ResponseStatusException(NOT_FOUND);
        return m;
    }

    public void upload(String owner,String file,int index,MultipartFile body) throws IOException {
        String id=key(owner,file);
        var m=part(id,index);
        if (!owner.equals(m.owner())) throw new ResponseStatusException(NOT_FOUND);
        if (!"vault.enc".equals(body.getOriginalFilename()) || !"application/octet-stream".equals(body.getContentType())
                || body.getSize()!=length(m.size(),index)) throw new ResponseStatusException(BAD_REQUEST);
        String k="p"+index;
        if(m.parts()!=null && m.parts().containsKey(k)) return;
        String lease="leases."+k;
        long now=System.currentTimeMillis();
        // A crashed uploader cannot hold a part indefinitely. A late response cannot overwrite a retry.
        var available=where("_id").is(id).and("sealed").is(false).and("parts."+k).exists(false)
                .orOperator(where(lease).exists(false),where(lease).lt(now-300_000));
        if(db.updateFirst(query(available),new Update().set(lease,now),Manifest.class).getMatchedCount()!=1)
            throw new ResponseStatusException(CONFLICT);
        var owned=query(where("_id").is(id).and(lease).is(now));
        TelegramMedia pointer;
        try {
            pointer=telegram.uploadDocument(body);
        } catch(IOException | RuntimeException ex) {
            db.updateFirst(owned,new Update().unset(lease),Manifest.class);
            throw ex;
        }
        var save=new Update().set("parts."+k,pointer).inc("received",1).unset(lease);
        if(db.updateFirst(owned,save,Manifest.class).getMatchedCount()!=1) {
            cleanup(List.of(pointer));
            throw new ResponseStatusException(CONFLICT);
        }
    }

    public Entry finish(String owner,String file) {
        return finishMove(owner,file,null);
    }

    Entry finishMove(String owner,String file,String batch) {
        String id=key(owner,file);
        if(batch==null && db.exists(query(where("_id").is(id).and("movement").exists(true)),Manifest.class))
            throw new ResponseStatusException(CONFLICT);
        Manifest m=batch==null?db.findById(id,Manifest.class):
                db.findOne(query(where("_id").is(id).and("movement").is(batch)),Manifest.class);
        if(m==null || !owner.equals(m.owner())) throw new ResponseStatusException(NOT_FOUND);
        if(m.complete())return m.entry();
        if(m.received()!=m.count() || m.parts().size()!=m.count())throw new ResponseStatusException(CONFLICT);
        for (int i=0;i<m.count();i++)
            if(m.parts().get("p"+i)==null)throw new ResponseStatusException(CONFLICT);
        // Seal before publishing. Repeating finish after a crash between writes is safe.
        if(db.updateFirst(query(where("_id").is(id).and("received").is(m.count()).and("entry.metadata").is(m.entry().metadata())),
                new Update().set("sealed",true),Manifest.class).getMatchedCount()!=1)
            throw new ResponseStatusException(CONFLICT);
        try {
            db.insert(new Stored(id,owner,m.entry(),null));
        }catch(DuplicateKeyException duplicate) {
            Stored old=db.findById(id,Stored.class);
            if(old==null || old.pointer()!=null || !m.entry().equals(old.entry())) throw duplicate;
        }
        db.updateFirst(query(where("_id").is(id)),new Update().set("complete",true),Manifest.class);
        return m.entry();
    }

    public byte[] download(String owner,String file,int index) {
        return readMove(owner,file,index,null);
    }

    byte[] readMove(String owner,String file,int index,String batch) {
        var m=part(key(owner,file),index);
        var pointer=m.parts()==null?null:m.parts().get("p"+index);
        if(!owner.equals(m.owner()) || pointer==null || (batch==null ? !m.complete() :
                !db.exists(query(where("_id").is(m.id()).and("movement").is(batch)),Manifest.class)))
            throw new ResponseStatusException(NOT_FOUND);
        byte[] bytes=telegram.downloadFile(telegram.getFile(pointer.getFileId()).getFilePath());
        if(bytes==null || bytes.length!=length(m.size(),index))throw new ResponseStatusException(BAD_GATEWAY);
        return bytes;
    }

    public void cancel(String owner,String file) {
        var pending=db.findAndRemove(query(where("_id").is(key(owner,file)).and("sealed").is(false).and("movement").exists(false)),Manifest.class);
        if(pending==null)throw new ResponseStatusException(NOT_FOUND);
        cleanup(pending.parts().values());
    }

    private void cleanup(Collection<TelegramMedia> pointers) {
        telegram.removeMessages(pointers.stream().map(p->Media.builder().media(p).build()).toList());
    }
}
