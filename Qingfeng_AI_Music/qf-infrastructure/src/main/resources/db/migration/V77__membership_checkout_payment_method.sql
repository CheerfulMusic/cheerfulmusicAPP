ALTER TABLE stripe_membership_checkout
  ADD COLUMN payment_method VARCHAR(16) NOT NULL DEFAULT 'card';
