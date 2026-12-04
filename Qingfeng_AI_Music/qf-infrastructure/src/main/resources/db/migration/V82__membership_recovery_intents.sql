ALTER TABLE stripe_membership_upgrade
  ADD COLUMN cancel_requested BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE stripe_membership_upgrade SET cancel_requested=TRUE WHERE state='CANCEL_REQUESTED';

ALTER TABLE paypal_membership_checkout
  ADD COLUMN closed_at TIMESTAMP(6) NULL;

ALTER TABLE paypal_membership_checkout
  ADD COLUMN history_through TIMESTAMP(6) NULL;
