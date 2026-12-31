package com.argha.telestore.service;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.entity.Media;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

// The manifest authorizes the versions selected at invitation time. Also require
// live containment so moving an item outside the folder immediately cuts off reads.
public final class EncryptedFolderPlan {
    static final int LIMIT=200;
    public record Member(String id, String path, long size, Media.Encryption encryption) {}
    public record Snapshot(String name, String revision, List<Member> files) {
        Map<String,String> versions() {
            var versions=new TreeMap<String,String>();
            for(var f:files) versions.put(f.encryption().fileId(),version(f.encryption()));
            return versions;
        }
    }
    static String hash(byte[] bytes) {
        try { return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static String version(Media.Encryption e) {
        return hash((e.keyId()+"."+e.wrappedKey()+"."+e.metadata()).getBytes(StandardCharsets.UTF_8));
    }
    private static Query active(String owner) {
        return query(where("userId").is(owner).and("trashId").is(null));
    }
    static Snapshot snapshot(MongoTemplate db,Folder root,Map<String,String> allowed) {
        String owner=root.getUserId();
        var tree=active(owner);
        tree.fields().include("name","parentFolderId");
        var children=new HashMap<String,List<Folder>>();
        for(var f:db.find(tree,Folder.class))
            children.computeIfAbsent(f.getParentFolderId(),k->new ArrayList<>()).add(f);
        var paths=new HashMap<String,String>();
        var todo=new ArrayDeque<String>();
        paths.put(root.getId(),"");
        todo.add(root.getId());
        while(!todo.isEmpty()) {
            String id=todo.remove();
            for(var child:children.getOrDefault(id,List.of())) {
                if(paths.containsKey(child.getId()))continue;
                paths.put(child.getId(),paths.get(id)+child.getName()+"/");
                todo.add(child.getId());
            }
        }
        var q=active(owner).addCriteria(where("folderId").in(paths.keySet()).and("encryption").ne(null));
        if(allowed!=null)q.addCriteria(where("encryption.fileId").in(allowed.keySet()));
        q.fields().include("folderId","size","encryption");
        var files=new ArrayList<Member>();
        var ids=new HashSet<String>();
        for(var m:db.find(q.limit(LIMIT+1),Media.class)) {
            var e=m.getEncryption();
            if(e==null || !paths.containsKey(m.getFolderId()))continue;
            if(allowed!=null && !version(e).equals(allowed.get(e.fileId())))continue;
            if(!ids.add(e.fileId()))throw new ResponseStatusException(CONFLICT);
            files.add(new Member(m.getId(),paths.get(m.getFolderId()),m.getSize(),e));
        }
        if(files.size()>LIMIT)throw new ResponseStatusException(CONTENT_TOO_LARGE);
        files.sort(Comparator.comparing(Member::id));
        var revision=new StringBuilder(root.getName());
        for(var file:files)revision.append('\0').append(file.id()).append('\0').append(file.path())
                .append('\0').append(version(file.encryption()));
        return new Snapshot(root.getName(),hash(revision.toString().getBytes(StandardCharsets.UTF_8)),files);
    }

    static Query member(MongoTemplate db,Folder root,Map<String,String> versions,String file) {
        if(versions==null || !versions.containsKey(file))throw new ResponseStatusException(NOT_FOUND);
        var q=active(root.getUserId()).addCriteria(where("encryption.fileId").is(file));
        q.fields().include("folderId","encryption");
        var m=db.findOne(q,Media.class);
        if(m==null || m.getEncryption()==null || !version(m.getEncryption()).equals(versions.get(file)))
            throw new ResponseStatusException(NOT_FOUND);
        var seen=new HashSet<String>();
        var id=m.getFolderId();
        while(id!=null && seen.add(id)) {
            if(root.getId().equals(id))
                return active(root.getUserId()).addCriteria(where("_id").is(m.getId()).and("folderId").is(m.getFolderId())
                        .and("encryption.metadata").is(m.getEncryption().metadata()).and("encryption.fileId").is(file));
            var parent=active(root.getUserId()).addCriteria(where("_id").is(id));
            parent.fields().include("parentFolderId");
            var folder=db.findOne(parent,Folder.class);
            if(folder==null)break;
            id=folder.getParentFolderId();
        }
        throw new ResponseStatusException(NOT_FOUND);
    }
}
