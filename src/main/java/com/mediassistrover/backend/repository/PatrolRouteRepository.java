package com.mediassistrover.backend.repository;

import com.mediassistrover.backend.entity.PatrolRoute;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PatrolRouteRepository extends JpaRepository<PatrolRoute, UUID> {
    Optional<PatrolRoute> findByCreatedByAccountIdAndRequestKey(UUID accountId, UUID requestKey);
}
