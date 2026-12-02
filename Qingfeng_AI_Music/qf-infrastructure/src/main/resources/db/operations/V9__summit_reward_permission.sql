INSERT INTO ops_access_role_permission(role_id,permission)
SELECT id,'SUMMIT_REWARDS_REDEEM' FROM ops_access_role
WHERE id='administrator' AND NOT EXISTS (
    SELECT 1 FROM ops_access_role_permission WHERE role_id='administrator' AND permission='SUMMIT_REWARDS_REDEEM'
);
