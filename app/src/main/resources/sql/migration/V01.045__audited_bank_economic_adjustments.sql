ALTER TABLE investory.bank_review_annual_travel_estimate
    ALTER COLUMN source_account_id DROP NOT NULL;

ALTER TABLE investory.bank_review_decision
    ALTER COLUMN kind TYPE varchar(24),
    ADD COLUMN split_rent_amount numeric(42,12),
    ADD COLUMN split_reimbursement_amount numeric(42,12),
    ADD COLUMN split_reimbursement_asset_id bigint REFERENCES investory.real_estate(id),
    ADD COLUMN split_rental_month date,
    DROP CONSTRAINT bank_review_decision_kind_check,
    ADD CONSTRAINT bank_review_decision_kind_check
        CHECK (kind IN ('INCOME', 'SPENDING', 'TAX', 'ESTIMATED_ALLOCATION', 'REFUND',
                        'REIMBURSEMENT', 'REVERSAL', 'REVIEW', 'EXCEPTIONAL',
                        'INVESTMENT_FUNDING', 'FX_EXCHANGE', 'COMPENSATION', 'RENTAL_RECEIPT',
                        'RENTAL_COST', 'BUSINESS_FUNDING', 'CASH_WITHDRAWAL', 'ESTIMATED_WITHDRAWAL',
                        'CATEGORY_REIMBURSEMENT', 'RENTAL_REIMBURSEMENT', 'MIXED_RENTAL_RECEIPT')),
    DROP CONSTRAINT bank_review_rental_asset_check,
    ADD CONSTRAINT bank_review_rental_asset_check
        CHECK ((kind NOT IN ('RENTAL_RECEIPT', 'MIXED_RENTAL_RECEIPT') OR rental_asset_id IS NOT NULL)
            AND (rental_asset_id IS NULL OR kind IN
                ('RENTAL_RECEIPT', 'RENTAL_COST', 'RENTAL_REIMBURSEMENT', 'MIXED_RENTAL_RECEIPT'))),
    ADD CONSTRAINT bank_review_rental_split_check CHECK (
        (kind = 'MIXED_RENTAL_RECEIPT' AND split_rent_amount IS NOT NULL AND split_rent_amount > 0
            AND split_reimbursement_amount IS NOT NULL AND split_reimbursement_amount > 0
            AND (split_rental_month IS NULL OR (extract(day FROM split_rental_month) = 1
                AND extract(year FROM split_rental_month) BETWEEN 1900 AND 2200)))
        OR (kind <> 'MIXED_RENTAL_RECEIPT' AND split_rent_amount IS NULL
            AND split_reimbursement_amount IS NULL AND split_reimbursement_asset_id IS NULL
            AND split_rental_month IS NULL));
