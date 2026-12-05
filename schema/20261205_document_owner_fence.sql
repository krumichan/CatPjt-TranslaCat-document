-- Owned by the standalone document service. Apply to its logical database before startup.
CREATE TABLE IF NOT EXISTS document_owner_fence (
    owner_id BIGINT NOT NULL,
    deletion_state VARCHAR(12) NOT NULL,
    PRIMARY KEY (owner_id)
) ENGINE=InnoDB;
