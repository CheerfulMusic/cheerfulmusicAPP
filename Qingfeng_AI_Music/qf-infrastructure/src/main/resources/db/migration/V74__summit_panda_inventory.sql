-- V66 fixed capacity as the original campaign ceiling. Use the actual gift stock for allocation.
ALTER TABLE summit_reward ADD CONSTRAINT ck_summit_panda_serial
    CHECK (serial_no IS NULL OR serial_no <= 110);

ALTER TABLE summit_reward_campaign ADD COLUMN voucher_capacity INTEGER NOT NULL DEFAULT 110;
ALTER TABLE summit_reward_campaign ADD CONSTRAINT ck_summit_panda_inventory
    CHECK (voucher_capacity BETWEEN 0 AND 110 AND issued <= voucher_capacity);
