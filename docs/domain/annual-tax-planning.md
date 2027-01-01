# Annual Polish securities tax planning

The read-only annual planner estimates PIT-38 securities tax. It never submits orders or transfers.
It is separate from the dashboard's performance `TaxCalculator`: that calculation uses portfolio
profit in base currency and is not a Polish tax return.

## Evidence and scope

- `GET /api/v1/portfolios/{portfolioId}/investment/tax/ledger-evidence?owner=...&fromYear=2021`
  returns existing position evidence for that owner and portfolio, including open rows and
  provenance IDs. Broker timestamps are **not** verified settlement dates. Combined commissions
  cannot establish separate dated fee legs. Account wrappers are not structured in the ledger.
- `POST .../tax/ledger-estimate` accepts owner, taxableAccountIds, year and filedLosses.
  It reads selected ledger positions and returns a provisional annual report and full-position
  loss candidates using cached USD quotes. This is a trade-date proxy with combined fees at
  disposal, not confirmed tax evidence; quote age is returned. It never writes to the ledger.
  The caller must confirm taxable wrappers and filed losses. Missing rows are counted.
- `POST .../tax/annual-plan` accepts a `Plan` (see `AnnualTaxPlanningService`): owner, year,
  historyComplete, history, losses, alternatives and candidates. Supply complete, reconciled
  trades including acquisition history, account IDs, instrument identity, wrapper, confirmed
  transfer-of-ownership dates and sequence, gross amounts and separately dated fees. Zero fees
  must be explicit. Only `TAXABLE_SECURITIES` are included; IKE, IKZE, crypto, dividends, interest
  and other categories are excluded. This does not calculate their taxes.
- `losses` are balances from filed returns, not inferred portfolio losses: year, original,
  remaining, oneTimeUsed. Losses expire after five following years; ordinary annual deduction
  is capped at 50% of original. A one-time deduction up to PLN 5m may be available. Confirm
  previous elections and source compatibility with the return.
- Each alternative contains additional hypothetical trades. Results show before/after tax,
  holdings and costs. `candidates` request the smallest tradable FIFO prefix that realizes a
  specified PLN loss, using a fixed sale fee, unit price and quantity increment. A null quantity
  means the target cannot be reached. Prices must reflect executable bid/ask assumptions.
- `POST .../tax/settlement-estimate` accepts tradeDate, businessDays, taxYear and a calendar
  with tradingClosures and settlementClosures. Supply venue/CSD-specific calendars. Estimates
  are not settlement confirmations. Check actual broker confirmations and holidays.

Example money: `{"amount": "100", "currency": "USD", "date": "2026-12-21"}`.
Dates on money are the legally applicable cost/revenue/fee dates, not necessarily execution
or settlement for every expense. The NBP adapter fetches direct Table A USD/PLN and EUR/PLN
observations; conversion uses the last published rate strictly before each date. Missing rates
fail closed. Future rates are unknown: date a forecast price with the observation date and treat
the output as a projection, not a final tax calculation.

The engine uses FIFO independently per account and instrument, including fractional quantities.
It does not support specific-lot elections, corporate actions, short positions, derivatives,
foreign tax credits or tax return rounding. Normalize verified corporate actions into the inputs
or obtain specialist review. It rejects sales without acquisition inventory. Missing history and
unconfirmed settlement dates are flagged, but `historyComplete` is a caller assertion, not an
independent verification. The planner cannot infer tax basis from displayed broker P&L.

Scenario fees are supplied commissions; spread must be reflected in the proposed prices. The
reported net immediate benefit subtracts supplied fees from the tax reduction. Future tax basis
and market risk can make a current reduction a deferral rather than permanent savings. Reported
amounts are estimates to grosz, not rounded filing amounts. Confirm returns with a Polish tax
professional. Do not self-match or use sham transactions.

## Sources

- [Ministry of Finance: securities sales and loss deductions](https://podatki.gov.pl/podatki-osobiste/pit/informacje-podstawowe/co-jest-opodatkowane/zbycie-akcji)
- [2026 PIT-38 guide](https://podatki-arch.mf.gov.pl/media/11108/broszura-do-pit-38-za-2026-r-do-publikacji.pdf)
- [PIT Act consolidated text](https://eli.gov.pl/api/acts/DU/2026/592/text/T/D20260592L.pdf)
- [NBP Table A API](https://api.nbp.pl/)
