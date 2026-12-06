-- Warning delivery survives return retries, voltage rebound and temporary battery tests.
ALTER TABLE RobotBatteryPolicy
    ADD COLUMN notification_episode_id BINARY(16) NULL,
    ADD COLUMN notification_rearm_since DATETIME(6) NULL;

UPDATE RobotBatteryPolicy
SET notification_episode_id = episode_id
WHERE episode_id IS NOT NULL AND return_source NOT IN ('TEST', 'TEST_EXPIRED')
  AND (low_notified OR critical_notified);

UPDATE RobotBatteryPolicy SET low_notified = FALSE, critical_notified = FALSE
WHERE notification_episode_id IS NULL;
