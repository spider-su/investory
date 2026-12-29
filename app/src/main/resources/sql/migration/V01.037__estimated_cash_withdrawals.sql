ALTER TABLE investory.bank_review_decision
    DROP CONSTRAINT bank_review_decision_kind_check,
    ADD CONSTRAINT bank_review_decision_kind_check
        CHECK (kind IN ('INCOME', 'SPENDING', 'TAX', 'ESTIMATED_ALLOCATION', 'REFUND',
                        'REIMBURSEMENT', 'REVERSAL', 'REVIEW', 'EXCEPTIONAL',
                        'INVESTMENT_FUNDING', 'FX_EXCHANGE', 'COMPENSATION',
                        'RENTAL_RECEIPT', 'RENTAL_COST', 'BUSINESS_FUNDING', 'CASH_WITHDRAWAL',
                        'ESTIMATED_WITHDRAWAL'));
