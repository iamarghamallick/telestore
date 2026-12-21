package com.argha.telestore.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.mongodb.repository.MongoRepository;

import com.argha.telestore.entity.Folder;

public interface FolderRepository extends MongoRepository<Folder, String> {

    Optional<Folder> findByUserIdAndIdAndTrashIdIsNull(String userId, String id);

    boolean existsByUserIdAndParentFolderIdAndNameAndTrashIdIsNull(String userId, String parentFolderId, String name);

    List<Folder> findByUserIdAndTrashIdIsNull(String userId);

    List<Folder> findByUserIdAndParentFolderIdAndTrashIdIsNull(String userId, String parentFolderId);

    boolean existsByUserIdAndIdAndTrashIdIsNull(String userId, String folderId);

}
