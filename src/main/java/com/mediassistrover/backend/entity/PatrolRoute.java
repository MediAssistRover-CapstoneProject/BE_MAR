package com.mediassistrover.backend.entity;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UuidGenerator;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "PatrolRoute", uniqueConstraints = @UniqueConstraint(columnNames = {"created_by_account_id", "request_key"}))
@Getter @Builder @NoArgsConstructor @AllArgsConstructor
public class PatrolRoute {
    @Id @GeneratedValue @UuidGenerator @Column(name = "route_id", columnDefinition = "BINARY(16)")
    private UUID routeId;
    @Column(nullable = false, length = 160)
    private String name;
    @ManyToOne(fetch = FetchType.LAZY, optional = false) @JoinColumn(name = "workflow_id")
    private Workflow workflow;
    @JdbcTypeCode(SqlTypes.JSON) @Column(nullable = false, columnDefinition = "JSON")
    private JsonNode inputs;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "created_by_account_id", columnDefinition = "BINARY(16)")
    private UUID createdByAccountId;
    @Column(name = "request_key", columnDefinition = "BINARY(16)")
    private UUID requestKey;
    @Column(name = "request_fingerprint", length = 64, columnDefinition = "CHAR(64)")
    private String requestFingerprint;

    public void replaceInputs(JsonNode validatedInputs) {
        this.inputs = validatedInputs.deepCopy();
    }
}
