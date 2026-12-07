ALTER TABLE `DeliveryRequest`
    ADD COLUMN `sos_handover_job_id` BINARY(16) NULL,
    ADD COLUMN `sos_handover_endpoint_id` BINARY(16) NULL,
    ADD COLUMN `sos_arrived_at` TIMESTAMP(6) NULL,
    ADD COLUMN `sos_recovered_at` TIMESTAMP(6) NULL,
    ADD COLUMN `sos_recovered_by_account_id` BINARY(16) NULL,
    ADD CONSTRAINT `fk_delivery_sos_endpoint` FOREIGN KEY (`sos_handover_endpoint_id`) REFERENCES `Endpoint` (`endpoint_id`),
    ADD CONSTRAINT `fk_delivery_sos_account` FOREIGN KEY (`sos_recovered_by_account_id`) REFERENCES `Account` (`account_id`);

ALTER TABLE `AuthVerification` DROP CHECK `ck_auth_verification_purpose`,
    ADD CONSTRAINT `ck_auth_verification_purpose` CHECK (`purpose` IN ('DELIVERY_SENDER','DELIVERY_RECEIVER','DELIVERY_SOS'));
ALTER TABLE `QrChallenge` DROP CHECK `ck_qr_challenge_purpose`,
    ADD CONSTRAINT `ck_qr_challenge_purpose` CHECK (`purpose` IN ('DELIVERY_SENDER','DELIVERY_RECEIVER','DELIVERY_SOS'));
