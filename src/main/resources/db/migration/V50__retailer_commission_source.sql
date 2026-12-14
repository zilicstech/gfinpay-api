-- RETAILER means the fee is taken from the retailer wallet, on top of the amount,
-- and the whole fee stays with the platform. It is not shared with the distributor or hub.

ALTER TABLE commission_rules DROP CONSTRAINT IF EXISTS chk_commission_source;

ALTER TABLE commission_rules
    ADD CONSTRAINT chk_commission_source CHECK (commission_source IN ('BANK', 'CUSTOMER', 'RETAILER'));
