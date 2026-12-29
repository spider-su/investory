ALTER TABLE investory.bank_spending_rule
    ADD COLUMN minimum_exclusive boolean NOT NULL DEFAULT false,
    ADD COLUMN registered_purpose varchar(500),
    ADD CONSTRAINT bank_spending_rule_exclusive_minimum_check CHECK (
        NOT minimum_exclusive OR (minimum_amount IS NOT NULL
            AND (maximum_amount IS NULL OR minimum_amount < maximum_amount))),
    ADD CONSTRAINT bank_spending_rule_registered_purpose_check CHECK (
        registered_purpose IS NULL OR (btrim(registered_purpose) <> ''
            AND (source_account_id IS NOT NULL OR account_match IS NOT NULL)
            AND ((operation_match IS NOT NULL AND operation_mode = 'EXACT')
                OR (title_match IS NOT NULL AND title_mode = 'EXACT' AND NOT normalized_merchant))));

ALTER TABLE investory.bank_spending_rule_application
    ADD COLUMN explanation text;
