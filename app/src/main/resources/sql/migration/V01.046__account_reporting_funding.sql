-- Account funding includes transfers; portfolio contribution totals remain unchanged.
CREATE OR REPLACE VIEW investory.app_v_account_statistics_reporting AS
SELECT
    s.account_id,
    s.valuation_currency,
    s.total_deposit,
    s.total_withdrawal,
    s.net_deposit,
    CASE WHEN f.missing_fx_count > 0 THEN NULL::numeric ELSE COALESCE(f.funding, 0) END AS account_net_deposit,
    s.cash_balance,
    s.market_value,
    s.equity,
    s.cost_base,
    s.realized_profit,
    s.unrealized_profit,
    s.dividends,
    s.interest,
    s.fees,
    s.taxes,
    s.converted_cash_subtotal,
    s.missing_fx_count,
    s.is_complete,
    s.activity_count,
    s.first_activity_at,
    s.last_activity_at,
    s.latest_snapshot_date,
    s.latest_return_pct,
    s.updated_at,
    s.cash_only,
    s.is_visible
FROM investory.app_v_account_statistics s
LEFT JOIN LATERAL (
    SELECT sum(n.account_flow_amount_in_account_currency) AS funding,
           count(*) FILTER (WHERE n.account_flow_amount_in_account_currency IS NULL) AS missing_fx_count
    FROM investory.app_v_normalized_cash_operation_flows n
    WHERE n.account_id = s.account_id
      AND n.normalized_category IN ('EXTERNAL_DEPOSIT', 'EXTERNAL_WITHDRAWAL',
                                    'INTERNAL_TRANSFER_IN', 'INTERNAL_TRANSFER_OUT')
) f ON true;
