ALTER TABLE `Account`
    ADD COLUMN patrol_schedule_robot_ids JSON NULL,
    ADD COLUMN battery_test_robot_ids JSON NULL;
