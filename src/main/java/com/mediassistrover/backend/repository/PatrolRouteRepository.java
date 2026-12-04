package com.mediassistrover.backend.repository;

import com.mediassistrover.backend.entity.PatrolRoute;
import com.mediassistrover.backend.enums.WorkflowStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PatrolRouteRepository extends JpaRepository<PatrolRoute, UUID> {
    Optional<PatrolRoute> findByCreatedByAccountIdAndRequestKey(UUID accountId, UUID requestKey);
    Page<PatrolRoute> findByWorkflowStatusAndWorkflowAcceptsNewJobsTrue(WorkflowStatus status, Pageable page);
    List<PatrolRoute> findByWorkflowWorkflowId(UUID workflowId);
}
