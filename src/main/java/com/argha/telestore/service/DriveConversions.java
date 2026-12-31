package com.argha.telestore.service;

import com.argha.telestore.entity.Media;
import com.argha.telestore.entity.MediaType;
import com.argha.telestore.entity.TelegramMedia;
import com.argha.telestore.service.VaultService.Entry;
import com.argha.telestore.service.impl.MediaServiceImpl;
import com.argha.telestore.service.impl.TelegramServiceImpl;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Clock;
import java.util.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class DriveConversions {
    private final MongoTemplate db;
    private final TelegramServiceImpl telegram;
    private final DriveTransactions transactions;
    private final AccountEncryptionService accounts;
    private final VaultMoves cleanup;
    private final Clock clock;

    public DriveConversions(MongoTemplate db, TelegramServiceImpl telegram, DriveTransactions transactions,
                            AccountEncryptionService accounts, VaultMoves cleanup, Clock clock) {
        this.db=db;
        this.telegram=telegram;
        this.transactions=transactions;
        this.accounts=accounts;
        this.cleanup=cleanup;
        this.clock=clock;
    }

    @jakarta.annotation.PostConstruct
    void indexes() {
        db.indexOps(Job.class).createIndex(new org.springframework.data.mongodb.core.index.Index()
                .on("owner",org.springframework.data.domain.Sort.Direction.ASC)
                .on("ticket.token",org.springframework.data.domain.Sort.Direction.ASC));
    }

    public record Begin(String keyId, boolean encrypt, List<String> files) {}
    public record Source(String file, String name, String type, long size, String revision, boolean split) {}
    public record Ticket(String token, String keyId, boolean encrypt, Source source) {}
    public record Progress(Ticket ticket, Entry entry, List<Integer> received, List<Integer> verified) {}
    public record State(List<Progress> jobs, List<String> pending) {}
    public record Finish(Entry entry, String name, String type) {}
    record Part(TelegramMedia pointer, String digest) {}
    @Document("drive_conversions")
    record Job(@Id String id, String owner, Ticket ticket, Entry entry, Map<String,Part> parts,
               Map<String,String> hashes, Map<String,Boolean> reads, Map<String,Boolean> verified) {}

    private static void require(boolean ok) {
        if(!ok) throw new ResponseStatusException(CONFLICT);
    }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static int count(long size) {
        return (int)Math.max(1,(size+VaultChunks.CHUNK-1)/VaultChunks.CHUNK);
    }
    static Source describe(Media m) {
        long size=m.getSize();
        require(size>=0 && size<=(long)VaultChunks.CHUNK*VaultChunks.LIMIT);
        var docs=m.documents().map(p->List.of(p.getChatId(),p.getMessageId(),p.getFileId())).toList();
        boolean split=m.getAdditionalParts()!=null && !m.getAdditionalParts().isEmpty();
        require(m.getEncryption()!=null ? docs.size()==count(size) && m.getMedia()==null :
                (split ? docs.size()==count(size) : docs.size()==1 || size==0));
        String revision=digest(Arrays.asList(docs,m.getEncryption(),m.getFolderId()).toString()
                .getBytes(StandardCharsets.UTF_8));
        return new Source(m.getId(),m.getFilename(),m.getMimeType(),size,revision,split);
    }
    private Query live(String owner,String file) {
        return query(where("_id").is(file).and("userId").is(owner).and("trashId").is(null));
    }
    private Media current(String owner,String file) {
        var media=db.findOne(live(owner,file),Media.class);
        if(media==null) throw new ResponseStatusException(NOT_FOUND);
        return media;
    }
    private void checkKey(String owner,String keyId) {
        var settings=accounts.settings(owner);
        require(settings!=null && settings.keyId().equals(keyId));
    }
    private static List<Integer> indices(Map<String,?> map) {
        return map.keySet().stream().map(k->Integer.parseInt(k.substring(1))).sorted().toList();
    }
    private static Progress progress(Job job) {
        return new Progress(job.ticket(),job.entry(),indices(job.parts()),indices(job.verified()));
    }
    public State state(String owner) {
        var queryJobs=query(where("owner").is(owner));
        queryJobs.fields().exclude("hashes","reads");
        var jobs=db.find(queryJobs,Job.class).stream().map(DriveConversions::progress).toList();
        var pending=db.find(query(where("owner").is(owner).and("_id").regex("^drive-")),VaultMoves.Cleanup.class);
        return new State(jobs,pending.stream().map(VaultMoves.Cleanup::id).toList());
    }

    public void begin(String owner,Begin request) {
        require(request.files()!=null && !request.files().isEmpty() && request.files().size()<=500);
        transactions.write(()->{
            checkKey(owner,request.keyId());
            for(String id:new LinkedHashSet<>(request.files())) {
                EncryptedUploads.cryptoId(id);
                var m=current(owner,id);
                var e=m.getEncryption();
                require(request.encrypt()==(e==null));
                if(e!=null) require(request.keyId().equals(e.keyId()) && EncryptedUploads.cryptoId(id).equals(e.fileId()));
                var ticket=new Ticket(UUID.randomUUID().toString(),request.keyId(),request.encrypt(),describe(m));
                var entry=e==null?null:new Entry(e.fileId(),e.wrappedKey(),e.metadata());
                db.insert(new Job(owner+":"+id,owner,ticket,entry,Map.of(),Map.of(),Map.of(),Map.of()));
            }
            return true;
        });
    }
    private Query match(String owner,String token) {
        return query(where("owner").is(owner).and("ticket.token").is(token));
    }
    public void prepare(String owner,String token,Entry entry) {
        EncryptedUploads.validate(entry);
        var q=match(owner,token).addCriteria(where("ticket.encrypt").is(true).and("entry").is(null));
        var job=db.findOne(q,Job.class);
        require(job!=null && EncryptedUploads.cryptoId(job.ticket().source().file()).equals(entry.fileId()));
        require(db.updateFirst(q,new Update().set("entry",entry),Job.class).getMatchedCount()==1);
    }
    private Job part(String owner,String token,int i) {
        require(i>=0 && i<VaultChunks.LIMIT);
        var q=match(owner,token);
        q.fields().include("ticket","entry","parts.p"+i,"hashes.p"+i);
        var job=db.findOne(q,Job.class);
        require(job!=null && job.entry()!=null && i<count(job.ticket().source().size()));
        return job;
    }
    private byte[] read(TelegramMedia pointer,int length,long offset,long total) {
        if(length==0) return new byte[0];
        require(pointer!=null);
        var remote=telegram.getFile(pointer.getFileId());
        byte[] bytes=telegram.downloadPart(remote.getFilePath(),offset,length,total);
        require(bytes!=null && bytes.length==length);
        return bytes;
    }
    public byte[] original(String owner,String token,int i) {
        var job=part(owner,token,i);
        var s=job.ticket().source();
        boolean encrypt=job.ticket().encrypt();
        int length=(int)VaultChunks.length(s.size(),i)-(encrypt?28:0);
        var q=live(owner,s.file()).addCriteria(where("size").is(s.size()));
        q.fields().include("media","encryption").slice("additionalParts",encrypt?Math.max(0,i-1):i,1);
        var m=db.findOne(q,Media.class);
        require(m!=null && (m.getEncryption()==null)==encrypt);
        boolean first=encrypt && (i==0 || !s.split());
        require(first || (m.getAdditionalParts()!=null && !m.getAdditionalParts().isEmpty()));
        var p=first ? m.getMedia() : m.getAdditionalParts().getFirst();
        boolean range=encrypt && !s.split();
        byte[] bytes=read(p,length,range?(long)i*VaultChunks.CHUNK:0,range?s.size():length);
        String hash=digest(bytes),field="hashes.p"+i;
        var filter=match(owner,token).addCriteria(where(field).in(Arrays.asList(null,hash)));
        require(db.updateFirst(filter,new Update().set(field,hash),Job.class).getMatchedCount()==1);
        return bytes;
    }

    public void upload(String owner,String token,int i,byte[] bytes) {
        var job=part(owner,token,i);
        String k="p"+i;
        require(job.hashes()!=null && job.hashes().containsKey(k));
        require(bytes.length==VaultChunks.length(job.ticket().source().size(),i)-(job.ticket().encrypt()?0:28));
        if(job.parts()!=null && job.parts().containsKey(k)) return;
        var p=bytes.length==0 ? null : telegram.uploadBytes(job.ticket().encrypt()?"drive.enc":"drive.bin",bytes);
        require(bytes.length==0 || (p!=null && p.getFileId()!=null && p.getChatId()!=null && p.getMessageId()!=null));
        var q=match(owner,token).addCriteria(where("parts."+k).exists(false));
        if(db.updateFirst(q,new Update().set("parts."+k,new Part(p,digest(bytes))),Job.class).getMatchedCount()!=1) {
            // A late response after cancellation or a competing upload cannot replace a verified part.
            if(p!=null) queue(owner,List.of(p));
            throw new ResponseStatusException(CONFLICT);
        }
    }
    public byte[] copy(String owner,String token,int i) {
        var job=part(owner,token,i);
        String k="p"+i;
        var staged=job.parts()==null?null:job.parts().get(k);
        require(staged!=null);
        int length=(int)VaultChunks.length(job.ticket().source().size(),i)-(job.ticket().encrypt()?0:28);
        var bytes=read(staged.pointer(),length,0,length);
        require(digest(bytes).equals(staged.digest()));
        require(db.updateFirst(match(owner,token),new Update().set("reads."+k,true),Job.class).getMatchedCount()==1);
        return bytes;
    }
    public void verify(String owner,String token,int i,String proof) {
        var job=part(owner,token,i);
        String k="p"+i;
        // The browser compares both plaintexts. Independently check the digest on the standard side.
        String field=job.ticket().encrypt()?"hashes."+k:"parts."+k+".digest";
        require(proof!=null && proof.matches("[a-f0-9]{64}"));
        var q=match(owner,token).addCriteria(where("reads."+k).is(true).and(field).is(proof));
        require(db.updateFirst(q,new Update().set("verified."+k,true),Job.class).getMatchedCount()==1);
    }

    void queue(String owner,List<TelegramMedia> docs) {
        if(!docs.isEmpty()) db.insert(docs.stream().map(p->new VaultMoves.Cleanup("drive-"+UUID.randomUUID(),
                owner,p.getChatId(),p.getMessageId())).toList(),VaultMoves.Cleanup.class);
    }
    public boolean retry(String owner,String id) {
        require(id.startsWith("drive-"));
        return cleanup.cleanup(owner,id);
    }
    public void cancel(String owner,String token) {
        transactions.write(()->{
            var job=db.findAndRemove(match(owner,token),Job.class);
            if(job!=null) queue(owner,job.parts().values().stream().map(Part::pointer).filter(Objects::nonNull).toList());
            return true;
        });
    }
    private static String label(String name) {
        require(name!=null && !name.isBlank() && name.length()<=1024 && name.chars().noneMatch(Character::isISOControl));
        return name;
    }
    public void finish(String owner,String token,Finish request) {
        transactions.write(()->{
            var job=db.findOne(match(owner,token),Job.class);
            require(job!=null && job.entry()!=null && job.entry().equals(request.entry()));
            var ticket=job.ticket();
            checkKey(owner,ticket.keyId());
            var source=ticket.source();
            var media=current(owner,source.file());
            require(source.equals(describe(media)) && ticket.encrypt()==(media.getEncryption()==null));
            var old=media.documents().toList();
            var parts=new ArrayList<TelegramMedia>();
            for(int i=0;i<count(source.size());i++) {
                String k="p"+i;
                var part=job.parts().get(k);
                require(part!=null && Boolean.TRUE.equals(job.verified().get(k)) && Boolean.TRUE.equals(job.reads().get(k)));
                if(part.pointer()!=null) parts.add(part.pointer());
                else require(!ticket.encrypt() && source.size()==0);
            }
            media.setEncryptedThumbnail(null);
            media.setSharing(null);
            media.setEncryptedGrants(null);
            media.setEncryptedAliases(null);
            media.setEncryptedFolderKeys(null);
            media.setVersionCreated(null);
            media.setVersionAuthor(null);
            if(!ticket.encrypt())queue(owner,EncryptedHistory.purge(db,owner,List.of(media.getId())));
            else media.setVersionCreated(clock.instant());
            if(ticket.encrypt()) {
                var e=job.entry();
                media.setEncryption(new Media.Encryption(ticket.keyId(),e.fileId(),e.metadata(),e.wrappedKey()));
                media.setFilename("Encrypted file");
                media.setMimeType("application/octet-stream");
                media.setExtension("");
                media.setMediaType(MediaType.OTHER);
                media.setMedia(null);
                media.setAdditionalParts(parts);
            } else {
                String type=request.type()==null || request.type().isBlank()?"application/octet-stream":label(request.type());
                org.springframework.http.MediaType.parseMediaType(type);
                media.setEncryption(null);
                media.setFilename(label(request.name()));
                media.setMimeType(type);
                media.setExtension(MediaServiceImpl.getExtension(request.name()));
                media.setMediaType(MediaServiceImpl.determineMediaType(type));
                media.setMedia(parts.isEmpty()?null:parts.getFirst());
                media.setAdditionalParts(parts.size()>1?parts.subList(1,parts.size()):null);
            }
            media.setUpdatedAt(clock.instant());
            db.save(media);
            var saved=current(owner,source.file());
            require(parts.equals(saved.documents().toList()) && Objects.equals(saved.getEncryption(),media.getEncryption())
                    && media.getFilename().equals(saved.getFilename()) && media.getSize().equals(saved.getSize()));
            require(db.remove(match(owner,token),Job.class).getDeletedCount()==1);
            queue(owner,old);
            return true;
        });
    }
}
