package com.argha.telestore.service;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import java.util.function.Supplier;

import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.argha.telestore.entity.Folder;
import com.argha.telestore.exception.FolderNotFoundException;
import com.mongodb.MongoException;

@Component
public class DriveTransactions {
    private final MongoTemplate db;
    private final TransactionTemplate transactions;

    public DriveTransactions(MongoTemplate db) {
        this.db = db;
        this.transactions = new TransactionTemplate(new MongoTransactionManager(db.getMongoDatabaseFactory()));
    }

    // Only retry transactions that MongoDB reports as aborted. Never repeat network side effects.
    public <T> T write(Supplier<T> changes) {
        for (int attempt = 0; ; attempt++) {
            try {
                return transactions.execute(status -> changes.get());
            } catch (RuntimeException error) {
                if (attempt >= 4 || !transientConflict(error)) throw error;
            }
        }
    }

    private boolean transientConflict(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof MongoException mongo && mongo.hasErrorLabel("TransientTransactionError"))
                return true;
        }
        return false;
    }

    // A write to the destination prevents an upload, move or restore from attaching a new
    // child concurrently with the transaction that is trashing that tree.
    public boolean touchParent(String userId, String id) {
        if (id == null) return true;
        return db.updateFirst(query(where("userId").is(userId).and("_id").is(id).and("trashId").is(null)),
                new Update().inc("childrenRevision", 1), Folder.class).getMatchedCount() == 1;
    }

    public void requireParent(String userId, String id) {
        if (!touchParent(userId, id)) throw new FolderNotFoundException("Parent folder not found");
    }
}
