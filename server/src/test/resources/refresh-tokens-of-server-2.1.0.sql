CREATE TABLE refresh_token_hashes (token_hash VARCHAR(64) NOT NULL PRIMARY KEY, user_id VARCHAR(256) NOT NULL, email VARCHAR(320) NULL, display_name VARCHAR(256) NULL, provider_name VARCHAR(64) NOT NULL, auth_time_epoch_seconds BIGINT NOT NULL, expires_at_epoch_seconds BIGINT NOT NULL)
CREATE INDEX refresh_token_hashes_user_id ON refresh_token_hashes (user_id)
CREATE INDEX refresh_token_hashes_expires_at_epoch_seconds ON refresh_token_hashes (expires_at_epoch_seconds)
