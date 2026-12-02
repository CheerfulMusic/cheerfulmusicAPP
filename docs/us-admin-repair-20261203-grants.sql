-- Pending review only. Not executed by this change.
-- First back up grants and schema, confirm the current role accounts and apply
-- db/distribution/V7__cover_sources.sql if missing. Stop on any mismatch.
-- Do not grant UPDATE on membership_period: the ledger query is fixed in code.
GRANT SELECT, INSERT, UPDATE ON qingfeng_music.distribution_cover_source
  TO 'qf_api_a_20261202'@'172.30.192.184';
GRANT SELECT, INSERT, UPDATE ON qingfeng_music.distribution_cover_source
  TO 'qf_api_b_20261202'@'172.23.40.163';
