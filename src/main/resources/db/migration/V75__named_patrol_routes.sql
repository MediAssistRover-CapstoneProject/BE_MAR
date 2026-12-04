CREATE TABLE `PatrolRoute` (
    `route_id` BINARY(16) NOT NULL PRIMARY KEY,
    `name` VARCHAR(160) NOT NULL,
    `workflow_id` BINARY(16) NOT NULL,
    `inputs` JSON NOT NULL,
    `created_at` DATETIME(6) NOT NULL,
    `created_by_account_id` BINARY(16) NULL,
    `request_key` BINARY(16) NULL,
    `request_fingerprint` CHAR(64) NULL,
    CONSTRAINT `fk_patrolroute_workflow` FOREIGN KEY (`workflow_id`) REFERENCES `Workflow` (`workflow_id`) ON DELETE CASCADE,
    CONSTRAINT `fk_patrolroute_creator` FOREIGN KEY (`created_by_account_id`) REFERENCES `Account` (`account_id`) ON DELETE SET NULL,
    UNIQUE KEY `uk_patrolroute_request` (`created_by_account_id`, `request_key`),
    INDEX `ix_patrolroute_created` (`created_at`, `route_id`)
);
