package com.codenova.backend.repository;

import com.codenova.backend.entity.AuthSession;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuthSessionRepository extends JpaRepository<AuthSession, String> {
    void deleteByUserId(String userId);
}
