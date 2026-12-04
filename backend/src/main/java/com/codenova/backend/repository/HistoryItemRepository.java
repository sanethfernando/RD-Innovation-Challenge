package com.codenova.backend.repository;

import com.codenova.backend.entity.HistoryItem;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface HistoryItemRepository extends JpaRepository<HistoryItem, String> {
    List<HistoryItem> findTop50ByUserIdOrderByCreatedAtDesc(String userId);
}
