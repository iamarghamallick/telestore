package com.argha.telestore.service;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Service
public class DriveSearch {
    static final int BATCH=100;
    public enum Kind { ALL, FILE, FOLDER }
    public enum Storage { ALL, STANDARD, ENCRYPTED }
    public record Filter(Kind kind,Storage storage,String name,Instant from,Instant until,
                         Long minBytes,Long maxBytes,int offset) {}
    public record Page(String owner,List<Folder> folders,List<Media> files,
                       Map<String,String> locations,Long next) {}
    private final MongoTemplate db;
    public DriveSearch(MongoTemplate db){this.db=db;}

    private static Criteria date(String field,Filter f) {
        var c=where(field);
        if(f.from()!=null)c.gte(f.from());
        if(f.until()!=null)c.lt(f.until());
        return c;
    }
    private static Query match(String owner,Filter f,boolean folder) {
        var c=where("userId").is(owner).and("trashId").is(null);
        if(f.from()!=null || f.until()!=null)
            c.orOperator(date("updatedAt",f),new Criteria().andOperator(where("updatedAt").is(null),date("createdAt",f)));
        if(f.name()!=null && !f.name().isBlank())
            c.and(folder?"name":"filename").regex(Pattern.compile(Pattern.quote(f.name().strip()),Pattern.CASE_INSENSITIVE));
        if(!folder) {
            if(f.storage()==Storage.STANDARD)c.and("encryption").is(null);
            if(f.storage()==Storage.ENCRYPTED)c.and("encryption").ne(null);
            if(f.minBytes()!=null || f.maxBytes()!=null) {
                var size=c.and("size");
                if(f.minBytes()!=null)size.gte(f.minBytes());
                if(f.maxBytes()!=null)size.lte(f.maxBytes());
            }
        }
        var q=query(c).with(Sort.by(Sort.Direction.DESC,"updatedAt","_id")).skip(f.offset()).limit(BATCH+1);
        q.fields().include("userId","createdAt","updatedAt");
        if(folder)q.fields().include("name","parentFolderId");
        else q.fields().include("filename","extension","folderId","mimeType","mediaType","size","encryption");
        return q;
    }

    public Page search(String owner,Filter f) {
        if(f.kind()==null || f.storage()==null || f.offset()<0 ||
                f.name()!=null && (f.name().length()>256 || f.storage()!=Storage.STANDARD) ||
                f.from()!=null && f.until()!=null && !f.from().isBefore(f.until()) ||
                f.minBytes()!=null && f.minBytes()<0 || f.maxBytes()!=null && f.maxBytes()<0 ||
                f.minBytes()!=null && f.maxBytes()!=null && f.minBytes()>f.maxBytes())
            throw new ResponseStatusException(BAD_REQUEST);
        // Both streams advance by the same offset. Never send Telegram pointers or sharing grants.
        List<Folder> folders=List.of();
        if(f.kind()!=Kind.FILE && f.storage()!=Storage.ENCRYPTED && f.minBytes()==null && f.maxBytes()==null)
            folders=db.find(match(owner,f,true),Folder.class);
        List<Media> files=f.kind()==Kind.FOLDER?List.of():db.find(match(owner,f,false),Media.class);
        boolean more=files.size()>BATCH || folders.size()>BATCH;
        files=files.stream().limit(BATCH).toList();
        folders=folders.stream().limit(BATCH).toList();
        var parents=new HashSet<String>();
        files.forEach(m->parents.add(m.getFolderId()));
        folders.forEach(d->parents.add(d.getParentFolderId()));
        parents.remove(null);
        var locations=new HashMap<String,String>();
        if(!parents.isEmpty()) {
            var q=query(where("userId").is(owner).and("trashId").is(null).and("_id").in(parents));
            q.fields().include("name");
            for(var parent:db.find(q,Folder.class))locations.put(parent.getId(),parent.getName());
        }
        return new Page(owner,folders,files,locations,more?(long)f.offset()+BATCH:null);
    }
}
