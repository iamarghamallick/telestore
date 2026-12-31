package com.argha.telestore.service;

import com.argha.telestore.entity.Folder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.bson.types.ObjectId;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;
import static org.springframework.http.HttpStatus.*;

@Service
public class FolderUploads {
    // Parent references are indices into this request. Only the destination is a Drive ID.
    public record Node(String name,Integer parent) {}
    public record Tree(String batch,String destination,List<Node> folders) {}
    @Document("folder_upload_receipts")
    record Receipt(@Id String id,String fingerprint,List<String> ids,Instant created) {}

    private final MongoTemplate db;
    private final DriveTransactions transactions;
    private final Clock clock;

    public FolderUploads(MongoTemplate db,DriveTransactions transactions,Clock clock) {
        this.db=db;
        this.transactions=transactions;
        this.clock=clock;
    }

    @jakarta.annotation.PostConstruct
    void indexes() {
        db.indexOps(Receipt.class).createIndex(new Index().on("created",Sort.Direction.ASC).expire(Duration.ofDays(1)));
    }

    private static void require(boolean ok) {
        if(!ok)throw new ResponseStatusException(BAD_REQUEST);
    }
    private static String validate(Tree tree) {
        require(tree.batch()!=null && tree.batch().matches("[0-9a-f]{32}") && tree.folders()!=null
                && !tree.folders().isEmpty() && tree.folders().size()<=10000);
        require(tree.destination()==null || tree.destination().matches("[a-zA-Z0-9_-]{1,128}"));
        var signature=new StringBuilder(Objects.toString(tree.destination(),""));
        int index=0;
        for(Node node:tree.folders()) {
            require(node!=null && node.parent()!=null && node.parent()>=-1 && node.parent()<index++);
            var name=node.name();
            require(name!=null && !name.isBlank() && name.length()<=512 && !name.equals(".") && !name.equals("..")
                    && !name.matches("(?s).*[\\p{Cntrl}/\\\\].*"));
            signature.append('\0').append(node.parent()).append(':').append(name);
        }
        return EncryptedFolderPlan.hash(signature.toString().getBytes(StandardCharsets.UTF_8));
    }

    public List<Folder> create(String owner,Tree tree) {
        String fingerprint=validate(tree);
        String key=owner+":"+tree.batch();
        return transactions.write(()->{
            if(!transactions.touchParent(owner,tree.destination()))throw new ResponseStatusException(NOT_FOUND);
            var receipt=db.findById(key,Receipt.class);
            if(receipt!=null)return replay(owner,tree,receipt,fingerprint);

            var siblings=query(where("userId").is(owner).and("trashId").is(null)
                    .and("parentFolderId").is(tree.destination()));
            siblings.fields().include("name");
            var names=new HashMap<Integer,Set<String>>();
            var root=new HashSet<String>();
            for(var f:db.find(siblings,Folder.class))root.add(f.getName());
            names.put(-1,root);
            var created=new ArrayList<Folder>();
            var now=clock.instant();
            for(var node:tree.folders()) {
                var used=names.computeIfAbsent(node.parent(),ignored->new HashSet<>());
                var name=node.name();
                for(int n=2;!used.add(name);n++)name=node.name()+" ("+n+")";
                var f=new Folder();
                f.setId(new ObjectId().toHexString());
                f.setUserId(owner);
                f.setParentFolderId(node.parent()<0?tree.destination():created.get(node.parent()).getId());
                f.setName(name);
                f.setCreatedAt(now);
                f.setUpdatedAt(now);
                created.add(f);
            }
            db.insert(created,Folder.class);
            db.insert(new Receipt(key,fingerprint,created.stream().map(Folder::getId).toList(),now));
            return created;
        });
    }

    // A lost HTTP response must not cause a second set of folders on retry.
    private List<Folder> replay(String owner,Tree tree,Receipt receipt,String fingerprint) {
        if(!fingerprint.equals(receipt.fingerprint()))throw new ResponseStatusException(CONFLICT);
        var q=query(where("userId").is(owner).and("trashId").is(null).and("_id").in(receipt.ids()));
        var byId=new HashMap<String,Folder>();
        for(var f:db.find(q,Folder.class))byId.put(f.getId(),f);
        var result=new ArrayList<Folder>();
        for(int i=0;i<tree.folders().size();i++) {
            var f=byId.get(receipt.ids().get(i));
            int parent=tree.folders().get(i).parent();
            String expected=parent<0?tree.destination():receipt.ids().get(parent);
            if(f==null || !Objects.equals(f.getParentFolderId(),expected))throw new ResponseStatusException(CONFLICT);
            result.add(f);
        }
        return result;
    }
}
