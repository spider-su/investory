ALTER TABLE investory.bank_review_decision
    ADD COLUMN rental_asset_id bigint REFERENCES investory.real_estate(id),
    ADD COLUMN funding_purpose varchar(16),
    DROP CONSTRAINT bank_review_decision_kind_check,
    ADD CONSTRAINT bank_review_decision_kind_check
        CHECK (kind IN ('INCOME', 'SPENDING', 'TAX', 'ESTIMATED_ALLOCATION', 'REFUND',
                        'REIMBURSEMENT', 'REVERSAL', 'REVIEW', 'EXCEPTIONAL',
                        'INVESTMENT_FUNDING', 'FX_EXCHANGE', 'COMPENSATION',
                        'RENTAL_RECEIPT', 'RENTAL_COST', 'BUSINESS_FUNDING', 'CASH_WITHDRAWAL')),
    ADD CONSTRAINT bank_review_rental_asset_check
        CHECK ((kind IN ('RENTAL_RECEIPT', 'RENTAL_COST')) = (rental_asset_id IS NOT NULL)),
    ADD CONSTRAINT bank_review_business_funding_check
        CHECK ((kind = 'BUSINESS_FUNDING') = (funding_purpose IS NOT NULL)
            AND (funding_purpose IS NULL OR funding_purpose IN ('RECURRING', 'ANNUAL_EXTRA', 'CAPITAL', 'UNKNOWN')));
