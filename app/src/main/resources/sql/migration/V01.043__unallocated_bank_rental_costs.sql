ALTER TABLE investory.bank_review_decision
    DROP CONSTRAINT bank_review_rental_asset_check,
    ADD CONSTRAINT bank_review_rental_asset_check CHECK (
        (kind <> 'RENTAL_RECEIPT' OR rental_asset_id IS NOT NULL)
        AND (rental_asset_id IS NULL OR kind IN ('RENTAL_RECEIPT', 'RENTAL_COST')));
