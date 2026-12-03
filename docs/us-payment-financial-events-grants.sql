-- Apply only after the approved V75 membership and distribution V9 migrations.
-- Before approval, capture the writer identity, table definitions, effective
-- roles and current SHOW GRANTS for these three exact user/host pairs.
-- The original grants and financial DDL are managed separately.

-- Both API processes check entitlement and show the payment evidence to finance.
GRANT SELECT (invoice_ref,owner_id,payment_intent_id,charge_id,environment,refund_minor,refund_review_minor,
              dispute_status,unfunded,review_required,revision,checked_at,financial_evidence)
    ON qingfeng_music.stripe_membership_payment
    TO 'qf_api_a_20261202'@'172.30.192.184', 'qf_api_b_20261202'@'172.23.40.163';
GRANT SELECT (invoice_ref,financial_revision,employee_id,note,reviewed_at),
      INSERT (invoice_ref,financial_revision,employee_id,note)
    ON qingfeng_music.stripe_membership_payment_review
    TO 'qf_api_a_20261202'@'172.30.192.184', 'qf_api_b_20261202'@'172.23.40.163';
GRANT SELECT (provider,merchant,environment,kind,resource_id,order_id,capture_id,currency,
              affected_minor,state,loss_minor,withdrawal_id,return_id,updated_at)
    ON qingfeng_music.distribution_payment_financial_event
    TO 'qf_api_a_20261202'@'172.30.192.184', 'qf_api_b_20261202'@'172.23.40.163';

-- The US worker binds each financial fact to its original transaction and
-- updates only the fields used for reconciliation. Membership lookup reads f.*.
GRANT SELECT (merchant,environment,payment_intent_id,charge_id,customer_id,invoice_ref,owner_id,
              refund_minor,refund_review_minor,dispute_status,unfunded,review_required,financial_evidence,revision,checked_at),
      INSERT (merchant,environment,payment_intent_id,charge_id,customer_id,invoice_ref,owner_id,
              refund_minor,refund_review_minor,dispute_status,unfunded,review_required,financial_evidence),
      UPDATE (refund_minor,refund_review_minor,dispute_status,unfunded,review_required,financial_evidence,revision,checked_at)
    ON qingfeng_music.stripe_membership_payment
    TO 'qf_worker_b_20261202'@'172.23.40.163';
GRANT SELECT (provider,merchant,environment,kind,resource_id,order_id,capture_id,currency,paid_minor,
              affected_minor,state,version,loss_minor,withdrawal_id,return_id,proof_json),
      INSERT (provider,merchant,environment,kind,resource_id,order_id,capture_id,currency,paid_minor,
              affected_minor,state,version,loss_minor,withdrawal_id,return_id,proof_json,updated_at),
      UPDATE (state,version,loss_minor,withdrawal_id,return_id,proof_json,updated_at)
    ON qingfeng_music.distribution_payment_financial_event
    TO 'qf_worker_b_20261202'@'172.23.40.163';
