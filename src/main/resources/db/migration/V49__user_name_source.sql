-- The account name comes from PAN when that record has a name, otherwise from Aadhaar.
ALTER TABLE users
    ADD COLUMN name_source TEXT;

ALTER TABLE users
    ADD CONSTRAINT chk_users_name_source CHECK (name_source IS NULL OR name_source IN ('AADHAAR', 'PAN'));
