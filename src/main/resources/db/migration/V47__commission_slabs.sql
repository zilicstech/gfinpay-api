-- Commission slabs: one service can price several transaction-amount bands.
-- A band includes both ends, so 1-1000 and 1001-2000 sit next to each other while
-- 1000-2000 is refused because 1000 already belongs to the first band.
-- Only live bands (effective_to IS NULL) are checked; closed ones are history.

ALTER TABLE commission_rules
    ALTER COLUMN slab_min SET DEFAULT 0,
    ALTER COLUMN slab_max SET DEFAULT 999999999,
    ALTER COLUMN total_rate_bp SET DEFAULT 0;

ALTER TABLE commission_rules DROP CONSTRAINT IF EXISTS chk_commission_slab;
ALTER TABLE commission_rules
    ADD CONSTRAINT chk_commission_slab CHECK (slab_min >= 0 AND slab_max >= slab_min);

CREATE INDEX IF NOT EXISTS idx_commission_rules_live_slab
    ON commission_rules (txn_type, slab_min, slab_max)
 WHERE effective_to IS NULL;

CREATE OR REPLACE FUNCTION forbid_commission_slab_overlap() RETURNS trigger AS $$
DECLARE
    clash RECORD;
BEGIN
    IF NEW.effective_to IS NOT NULL THEN
        RETURN NEW;
    END IF;
    SELECT slab_min, slab_max
      INTO clash
      FROM commission_rules
     WHERE txn_type = NEW.txn_type
       AND effective_to IS NULL
       AND id <> NEW.id
       AND NEW.slab_min <= slab_max
       AND NEW.slab_max >= slab_min
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'commission slab %-% overlaps live slab %-% for %',
            NEW.slab_min, NEW.slab_max, clash.slab_min, clash.slab_max, NEW.txn_type
            USING ERRCODE = 'exclusion_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_commission_rules_no_overlap ON commission_rules;
CREATE TRIGGER trg_commission_rules_no_overlap
    BEFORE INSERT OR UPDATE ON commission_rules
    FOR EACH ROW EXECUTE FUNCTION forbid_commission_slab_overlap();
