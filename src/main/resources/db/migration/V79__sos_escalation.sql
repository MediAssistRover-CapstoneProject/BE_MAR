ALTER TABLE EmergencyIncident
    ADD COLUMN sos_escalated_at DATETIME(6) NULL,
    ADD INDEX ix_sos_pending_escalation (incident_type, status, sos_escalated_at);
