-- One commission per service: where it comes from, how it is calculated, and how it is split.
-- BANK means the provider pays the commission and the customer is not charged extra.
-- CUSTOMER means the whole commission is collected on top of the transaction.
-- The four split percentages are shares of that commission and sum to 100, or to 0 when unset.

ALTER TABLE commission_rules
    ADD COLUMN IF NOT EXISTS commission_source     TEXT NOT NULL DEFAULT 'BANK',
    ADD COLUMN IF NOT EXISTS commission_value      NUMERIC(18,4) NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS customer_charge_min   NUMERIC(18,4) NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS retailer_split_pct    NUMERIC(5,2) NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS distributor_split_pct NUMERIC(5,2) NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS hub_split_pct         NUMERIC(5,2) NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS platform_split_pct    NUMERIC(5,2) NOT NULL DEFAULT 0;

ALTER TABLE commission_rules DROP CONSTRAINT IF EXISTS chk_commission_source;
ALTER TABLE commission_rules DROP CONSTRAINT IF EXISTS chk_commission_split;

ALTER TABLE commission_rules
    ADD CONSTRAINT chk_commission_source CHECK (commission_source IN ('BANK', 'CUSTOMER')),
    ADD CONSTRAINT chk_commission_split CHECK (
        retailer_split_pct + distributor_split_pct + hub_split_pct + platform_split_pct = 100
        OR (
            retailer_split_pct = 0
            AND distributor_split_pct = 0
            AND hub_split_pct = 0
            AND platform_split_pct = 0
        )
    );

-- Carry the live rules across. A customer charge (today only DMT) becomes the commission total,
-- and each party's previous reward becomes its share of that total. Rewards that were larger than
-- the collected charge are scaled down so the platform slice cannot go negative. Closed rows stay
-- at the zero default, which the check allows.
DO $$
DECLARE
    rec RECORD;
    reward_mode TEXT;
    charge_mode TEXT;
    new_type TEXT;
    src TEXT;
    retailer_v NUMERIC;
    distributor_v NUMERIC;
    hub_v NUMERIC;
    party_sum NUMERIC;
    total_value NUMERIC;
    charge_min NUMERIC;
    modes_match BOOLEAN;
    denom NUMERIC;
    r NUMERIC;
    d NUMERIC;
    h NUMERIC;
    p NUMERIC;
    overflow NUMERIC;
BEGIN
    FOR rec IN SELECT * FROM commission_rules WHERE effective_to IS NULL LOOP
        reward_mode := CASE
            WHEN upper(COALESCE(rec.commission_type, 'PERCENT')) IN ('FLAT', 'FIXED') THEN 'FIXED'
            ELSE 'PERCENT'
        END;
        IF rec.surcharge_value IS NOT NULL THEN
            src := 'CUSTOMER';
            charge_mode := CASE
                WHEN upper(COALESCE(rec.surcharge_type, 'PERCENT')) IN ('FLAT', 'FIXED') THEN 'FIXED'
                ELSE 'PERCENT'
            END;
            total_value := rec.surcharge_value;
            charge_min := CASE WHEN charge_mode = 'PERCENT' THEN COALESCE(rec.surcharge_min, 0) ELSE 0 END;
        ELSE
            src := 'BANK';
            charge_mode := reward_mode;
            total_value := 0;
            charge_min := 0;
        END IF;
        new_type := charge_mode;
        modes_match := reward_mode = charge_mode;

        IF reward_mode = 'FIXED' THEN
            retailer_v := COALESCE(rec.retailer_amount, 0);
            distributor_v := COALESCE(rec.distributor_amount, 0);
            hub_v := COALESCE(rec.hub_amount, 0);
        ELSE
            retailer_v := COALESCE(rec.retailer_share_pct, 0);
            distributor_v := COALESCE(rec.distributor_share_pct, 0);
            hub_v := COALESCE(rec.hub_share_pct, 0);
        END IF;
        party_sum := retailer_v + distributor_v + hub_v;
        IF src = 'BANK' THEN
            total_value := party_sum;
        END IF;

        r := 0; d := 0; h := 0; p := 0;
        IF total_value > 0 AND modes_match AND party_sum > 0 THEN
            denom := GREATEST(party_sum, total_value);
            r := round(retailer_v / denom * 100, 2);
            d := round(distributor_v / denom * 100, 2);
            h := round(hub_v / denom * 100, 2);
            IF r + d + h > 100 THEN
                overflow := r + d + h - 100;
                IF r >= d AND r >= h THEN
                    r := r - overflow;
                ELSIF d >= h THEN
                    d := d - overflow;
                ELSE
                    h := h - overflow;
                END IF;
            END IF;
            p := 100 - (r + d + h);
        ELSIF total_value > 0 THEN
            p := 100;
        END IF;

        UPDATE commission_rules
           SET commission_source = src,
               commission_type = new_type,
               commission_value = total_value,
               customer_charge_min = charge_min,
               retailer_split_pct = r,
               distributor_split_pct = d,
               hub_split_pct = h,
               platform_split_pct = p
         WHERE id = rec.id;
    END LOOP;
END $$;
