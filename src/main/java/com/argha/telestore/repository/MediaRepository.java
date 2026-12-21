package com.argha.telestore.repository;

import com.argha.telestore.entity.Media;

import java.util.List;
import java.util.Optional;

import org.springframework.data.mongodb.repository.MongoRepository;

public interface MediaRepository extends MongoRepository<Media, String> {

    List<Media> findAllByUserIdAndTrashIdIsNull(String userId);

    Optional<Media> findByUserIdAndIdAndTrashIdIsNull(String userId, String id);

}
