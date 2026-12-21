package com.argha.telestore.service.impl;

import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Service;

import com.argha.telestore.dto.folder.CreateFolderRequest;
import com.argha.telestore.dto.folder.UpdateFolderRequest;
import com.argha.telestore.entity.Folder;
import com.argha.telestore.exception.FolderNotFoundException;
import com.argha.telestore.repository.FolderRepository;
import com.argha.telestore.service.FolderService;
import com.argha.telestore.service.TrashService;
import com.argha.telestore.service.DriveTransactions;

@Service
public class FolderServiceImpl implements FolderService {

    private final FolderRepository folderRepo;

    private final TrashService trash;
    private final DriveTransactions transactions;

    public FolderServiceImpl(FolderRepository folderRepo, TrashService trash, DriveTransactions transactions) {
        this.folderRepo = folderRepo;
        this.trash = trash;
        this.transactions = transactions;
    }

    public Folder createFolder(String userId, CreateFolderRequest request) {
        return transactions.write(() -> create(userId, request));
    }

    private Folder create(String userId, CreateFolderRequest request) {
        String name = request.getName().trim();
        String parentFolderId = request.getParentFolderId();

        if (parentFolderId != null && !parentFolderId.isBlank()) {
            transactions.requireParent(userId, parentFolderId);
        } else {
            parentFolderId = null;
        }

        if (folderRepo.existsByUserIdAndParentFolderIdAndNameAndTrashIdIsNull(userId, parentFolderId, name)) {
            throw new RuntimeException("A folder with this name already exists");
        }

        Folder folder = new Folder();
        folder.setUserId(userId);
        folder.setName(name);
        folder.setParentFolderId(parentFolderId);
        folder.setCreatedAt(Instant.now());
        folder.setUpdatedAt(Instant.now());

        return folderRepo.save(folder);
    }

    public List<Folder> getAllFolders(String userId) {
        return folderRepo.findByUserIdAndTrashIdIsNull(userId);
    }

    public Folder getFolder(String userId, String id) {
        return folderRepo.findByUserIdAndIdAndTrashIdIsNull(userId, id)
                .orElseThrow(() -> new FolderNotFoundException("Folder not found"));
    }

    public List<Folder> getChildFolders(String userId, String parentFolderId) {
        return folderRepo.findByUserIdAndParentFolderIdAndTrashIdIsNull(userId, parentFolderId);
    }

    public Folder updateFolder(
            String userId,
            String id,
            UpdateFolderRequest request) {

        return transactions.write(() -> update(userId, id, request));
    }

    private Folder update(String userId, String id, UpdateFolderRequest request) {
        Folder folder = getFolder(userId, id);

        String newName = request.getName();
        String newParentFolderId = request.getParentFolderId();

        // Validate destination
        if (newParentFolderId != null) {

            // Make sure destination belongs to this user
            transactions.requireParent(userId, newParentFolderId);

            // Prevent circular hierarchy
            if (isDescendant(userId, folder.getId(), newParentFolderId)) {
                throw new RuntimeException(
                        "A folder cannot be moved inside itself or one of its descendants");
            }
        }

        // Prevent duplicate folder names in destination
        boolean parentChanged = !java.util.Objects.equals(
                folder.getParentFolderId(),
                newParentFolderId);

        boolean nameChanged = !folder.getName().equals(newName);

        if (nameChanged || parentChanged) {

            if (folderRepo.existsByUserIdAndParentFolderIdAndNameAndTrashIdIsNull(
                    userId,
                    newParentFolderId,
                    newName)) {

                throw new RuntimeException(
                        "A folder with this name already exists in the destination");
            }
        }

        folder.setName(newName);
        folder.setParentFolderId(newParentFolderId);
        folder.setUpdatedAt(Instant.now());

        return folderRepo.save(folder);
    }

    public void deleteFolder(String userId, String id) {
        trash.moveFolder(userId, id);
    }

    public boolean existFolder(String userId, String folderId) {
        return folderId == null || folderRepo.existsByUserIdAndIdAndTrashIdIsNull(userId, folderId);
    }

    private boolean isDescendant(
            String userId,
            String folderId,
            String potentialParentId) {

        String currentId = potentialParentId;

        while (currentId != null) {

            if (folderId.equals(currentId)) {
                return true;
            }

            Folder current = getFolder(userId, currentId);
            currentId = current.getParentFolderId();
        }

        return false;
    }
}
