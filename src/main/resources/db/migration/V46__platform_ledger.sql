-- The platform's own book. A CREDIT is money coming in (from a bank, a customer, or a partner
-- wallet debit). A DEBIT is money going out. The platform result for any set of rows is
-- sum(CREDIT) - sum(DEBIT). Rows are append-only, same as ledger_entries.
CREATE TABLE platform_ledger (
    id                   BIGSERIAL PRIMARY KEY,
    posting_group        UUID NOT NULL,
    transaction_id       UUID REFERENCES transactions(id),
    entry_date           DATE NOT NULL DEFAULT current_date,
    txn_type             TEXT NOT NULL,
    entry_kind           TEXT NOT NULL,
    direction            TEXT NOT NULL CHECK (direction IN ('CREDIT', 'DEBIT')),
    amount               NUMERIC(18,4) NOT NULL CHECK (amount > 0),
    counterparty_type    TEXT NOT NULL,
    counterparty_user_id UUID REFERENCES users(id),
    counterparty_ref     TEXT,
    wallet_id            UUID REFERENCES wallets(id),
    rule_id              UUID REFERENCES commission_rules(id),
    retailer_user_id     UUID REFERENCES users(id),
    distributor_user_id  UUID REFERENCES users(id),
    hub_id               UUID REFERENCES hubs(id),
    narration            TEXT NOT NULL,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_platform_ledger_kind CHECK (
        entry_kind IN ('PRINCIPAL', 'COMMISSION', 'SETTLEMENT', 'TOPUP', 'ADJUSTMENT', 'REVERSAL')
    ),
    CONSTRAINT chk_platform_ledger_party CHECK (
        counterparty_type IN ('BANK', 'CUSTOMER', 'RETAILER', 'DISTRIBUTOR', 'HUB', 'ADMIN')
    )
);

CREATE INDEX idx_platform_ledger_date ON platform_ledger (entry_date);
CREATE INDEX idx_platform_ledger_type_date ON platform_ledger (txn_type, entry_date);
CREATE INDEX idx_platform_ledger_txn ON platform_ledger (transaction_id);
CREATE INDEX idx_platform_ledger_group ON platform_ledger (posting_group);
CREATE INDEX idx_platform_ledger_party_date ON platform_ledger (counterparty_type, entry_date);
CREATE INDEX idx_platform_ledger_retailer_date ON platform_ledger (retailer_user_id, entry_date);

CREATE TRIGGER trg_platform_ledger_immutable
    BEFORE UPDATE OR DELETE ON platform_ledger
    FOR EACH ROW EXECUTE FUNCTION forbid_ledger_mutation();
