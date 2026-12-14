-- One durable row per network attempt; fail migration on duplicate historical identities.
ALTER TABLE gw_call_attempt ADD CONSTRAINT uk_gw_attempt_identity UNIQUE (request_id, attempt_no);
