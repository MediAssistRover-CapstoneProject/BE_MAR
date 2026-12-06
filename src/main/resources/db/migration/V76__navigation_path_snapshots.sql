CREATE TABLE MovePlanSnapshot (
    job_step_id BINARY(16) NOT NULL,
    endpoint_id BINARY(16) NOT NULL,
    first_plan JSON NOT NULL,
    latest_plan JSON NOT NULL,
    PRIMARY KEY (job_step_id, endpoint_id),
    FOREIGN KEY (job_step_id) REFERENCES JobStep(job_step_id) ON DELETE CASCADE
);

CREATE TABLE IncidentResponseRoute (
    incident_id BINARY(16) PRIMARY KEY,
    route_json JSON NOT NULL,
    FOREIGN KEY (incident_id) REFERENCES EmergencyIncident(incident_id) ON DELETE CASCADE
);
