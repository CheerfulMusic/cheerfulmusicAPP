INSERT INTO ops_access_role_permission(role_id,permission)
SELECT id,'USER_ENTITLEMENTS_VIEW' FROM ops_access_role WHERE id='administrator'
  AND NOT EXISTS (SELECT 1 FROM ops_access_role_permission WHERE role_id='administrator' AND permission='USER_ENTITLEMENTS_VIEW');
INSERT INTO ops_access_role_permission(role_id,permission)
SELECT id,'USER_CREDITS_GRANT' FROM ops_access_role WHERE id='administrator'
  AND NOT EXISTS (SELECT 1 FROM ops_access_role_permission WHERE role_id='administrator' AND permission='USER_CREDITS_GRANT');
INSERT INTO ops_access_role_permission(role_id,permission)
SELECT id,'USER_MEMBERSHIP_GRANT' FROM ops_access_role WHERE id='administrator'
  AND NOT EXISTS (SELECT 1 FROM ops_access_role_permission WHERE role_id='administrator' AND permission='USER_MEMBERSHIP_GRANT');
INSERT INTO ops_access_role_permission(role_id,permission)
SELECT id,'USER_ENTITLEMENTS_AUDIT' FROM ops_access_role WHERE id='administrator'
  AND NOT EXISTS (SELECT 1 FROM ops_access_role_permission WHERE role_id='administrator' AND permission='USER_ENTITLEMENTS_AUDIT');
