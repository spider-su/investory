# Planning timeline

This document defines the planning lifecycle and source-of-truth boundaries. Retirement funding and
simulation formulas are canonical in [`retirement-simulation.md`](retirement-simulation.md).

## States

| State | Meaning | Source |
|-------|---------|--------|
| **Actual** | A past reviewed annual fact snapshot. | Immutable planning persistence: derived and approved values. |
| **Live** | The current calendar year. | Current normalized Investment and Long-Term state plus permitted planning values. |
| **Projected** | A future planning year. | Deterministic output from the saved plan and one canonical projection. |

Projected `SimulationYear` values are never persisted as historical or accounting facts.

The states intentionally have different mutability:

```text
Past     = facts = immutable after review/close
Current  = live state = changes with current Investory data
Future   = plan = reproducible from canonical plan state
```

Source-domain changes do not cross these boundaries implicitly. A new import, market valuation,
rental-contract edit, bond update, or other source change may alter Live state. It never rewrites a
closed Actual year and never changes the source facts recorded for that year.

## Historical lifecycle

A past year begins as a planning **DRAFT**. The application derives reliable market values from the
canonical monthly portfolio-performance reporting data and marks unavailable planning values explicitly.
The user may supply planning-only approved values where the source is unavailable.

Closing is explicit and only permitted after the calendar year ends. A close requires:

- net worth or market assets;
- core spending;
- discretionary spending; and
- real-estate value when the draft has an unavailable real-estate value.

Net worth is optional when trustworthy Market assets are present. Historical Market assets, income,
withdrawals, and return are marked accounting-derived only when the portfolio-performance source has
all twelve unique January–December records. Partial monthly history is unavailable for annual
planning purposes and cannot satisfy the portfolio-value close anchor. Net worth is not reconstructed
from Market assets plus real estate because other assets, liabilities, valuation dates, or historical
FX may be missing. A closed snapshot may therefore remain partial by design.

A closed snapshot is stable: later accounting imports, market valuation changes, simulation changes, and
baseline changes do not rewrite it. Reopen is explicit; it returns the planning record to **DRAFT** and
does not recompute or mutate accounting facts automatically. Closing a reopened year appends the
next immutable approval revision. Reopening does not change previously approved revisions.

## Planned, actual, and unavailable values

`BASELINE` is the planned value captured from the canonical projection. `ACTUAL` is the
reviewed historical value: it may be long-term-derived/accounting-derived or explicitly entered by
the reviewer. Planning values preserve a separate source marker. Important sources include
accounting-derived, portfolio-derived, long-term-derived, simulation-baseline, user override, and
unavailable.

Portfolio facts such as market assets, safe reserve, fixed income, equity, and canonical returns
cannot be manually overridden. Historical `NET_WORTH` is the reviewer-owned year-end planning
snapshot: during a DRAFT it may be entered or corrected as a `USER_OVERRIDE`, remains isolated from
accounting data, and freezes when the year closes. It becomes editable again only after explicit
reopen. Planning flows such as core spending and discretionary spending may also be entered when no
reliable historical source exists. `PASSIVE_INCOME` remains readable
only for legacy snapshots; new derivation uses explicit `RENTAL_INCOME`, `BOND_INCOME`, and other
supported categories instead.

Long-Term historical income uses calendar-accrued rental-contract economics exposed by
`LongTermAssetAnnualSnapshotReader`. It applies the same income, landlord-expense, and property-level
rental-tax rules as the Long-Term overview, while the overview annualizes the contract effective on its current
boundary date. Current asset
balances are not claimed as historical Dec-31 values without a dated valuation source, so real
estate, bond, and cash-reserve balances may remain unavailable. Refresh derived values updates only
open-year actual candidates and never changes the baseline or a user override.

Manual corrections never update `positions`, `cash_operations`, `account_daily`, reporting views, price
history, FX history, or API response data.

## Current year and baseline

The Live year is always the calendar year. It reads current normalized economic state through the
Investment and Long-Term public planning contracts, then overlays permitted current planning values.
A baseline stores selected expected metrics from a chosen plan projection together with plan identity
and capture time.

The baseline means “expected according to this plan when captured.” Editing the plan, changing the
calendar year, or switching display currency does not alter it. Only an explicit set/refresh/replace
baseline action may do so.

## Future projection and current-year bridge

Future projection starts after the Live year. The current live state is bridged to expected year end first;
the next calendar year starts from that bridged state, not from a mid-year portfolio as though it were
1 January.

The bridge uses the remaining calendar-day fraction for recurring spending, funding, contributions,
passive income, pension, and continuously modelled returns. Working-year external investment
contributions go directly to Equities and use that same fraction; employment income remains informational. Retired years apply spending and
the configured funding strategy. Contractual income facts are netted for tax and become bridge cash;
contractual return facts affect the asset balance and are not passive income. A remaining maturity
moves the contractual balance to `LIQUID_CASH`, and leaves
a zero-valued asset identity. Current-year events and redemptions are applied once in the bridge; future
events and unmatured assets remain in the next full-year assumptions. Contractual effects use the remaining
calendar fraction; exact in-year maturity uses the bridge clock date. This is deterministic annual
bridging, not monthly cash-flow simulation.

When the Investment profile supplies `investmentIncomeBase`, the current-year Equity boundary starts
from that source-owned base and applies the plan's full annual Equity return. The resulting year-end
Equity value becomes the next projected year's starting value. If that base is unavailable, the bridge
uses the live profile's Equity value and its remaining-year projection.

The current-year Bond boundary applies the full annual capitalized Bond yield to the live Bond
starting balance. For frozen source bonds, cash payouts are not also capitalized; allocation-only
bonds use the plan rate as fallback. The bridge adjusts the simulated year-end balance by the
difference from its remaining-period return, preserving any projected withdrawals. That expected
end becomes the next projected year's Bond starting value.

The first full projected year starts rental-income growth from the current factual annualized rental
income, carried through the bridge. The saved plan supplies the effective rental growth rate applied
from that boundary; a previously captured rental-income baseline does not replace the live amount.

LIVE spending growth uses the explicit annualized current-year spending outlook provided by the
planning boundary, compared with the latest reliable completed-year actual. A partial-year actual
alone is insufficient history. The safe-reserve floor uses recurring spending need only; current-year
one-off expenses affect that year's funding gap, not the reserve floor.

The Annual Bank Review can stage core and discretionary spending in a historical draft after the
owner confirms account scope and supplies a split that sums to booked spending in Planning's
canonical local currency, converted at each booking date. Normalized review exclusions do not
remove spending from that staging basis. Staging requires verified full statement coverage for
accounts marked as expected statement sources, no unresolved bookings or estimated consumption,
and usable FX.
Staging does not close the year or rebaseline a retirement plan; review and closure still use the
normal Planning Timeline completeness rules. The staged spending notes identify the verified
statement windows so the closed revision retains the spending source.

In **Accounts and imports**, name accounts, declare their roles and mark which accounts should
provide statements. A known destination is not a missing statement. Family and external roles
do not establish ownership; a descriptive name never establishes it. Canonical mBank account
matching accepts apostrophe-wrapped identifiers from older uploads without modifying raw evidence.
Verified windows that cross December and January contribute only their days in each review year.

In **Transaction review**, start with the unclassified queue. Suggestions are previews; confirm the
kind and original booking before saving. An owned transfer needs uniquely reciprocal bookings.
An outgoing movement to a declared investment account is capital funding unless paired as an
owned transfer. An estimate requires an explicit decision and an owned destination without
coverage or bookings for the year. Do not infer consumption or refunds from the counterparty name.
Verified adjustments reduce spending using the adjustment booking date. Excluding either side from
normalized totals excludes the entire linked purchase/adjustment family without changing factual cash.

In **Overview**, factual amounts reconcile to net booked cash by original currency. Unclassified
signed cash, gross credits, gross debits and count appear separately in annual and monthly exports.
Owned transfers may net to zero despite activity; estimates and capital movements are not household
spending. Normalized amounts use PLN and booking-date FX; the portfolio-base equivalent is optional.

When historical statement coverage is incomplete and at least one statement is present, the
owner can approve a provisional bank revision with a reason. The revision freezes
registered-account coverage and the contributing statement date ranges, booked and normalized totals
(or why normalization was unavailable), per-booking classification and spending links, and the normalized exclusions in
effect at approval. It is linked to an
existing open historical Planning year and visible there, but does not create a year, stage spending, close Planning,
or feed historical actuals or Retirement. Later imports and approvals do not rewrite it.

From a finalized year, the user can explicitly rebaseline a selected retirement plan with the
year's approved core and discretionary amounts. The command captures the current financial
baseline and applies those two amounts as-is, without an inflation adjustment. Reopened years
cannot supply approved spending; drafts, page navigation, and scenario previews never change the
saved plan.

### Shared spending categories

With full historical statement coverage, resolved bookings and available normalized totals, the owner
can approve a complete snapshot against an open Planning draft. The owner may separately opt in to
preserving normalized recurring spending as a reference baseline for Retirement when all included
spending and adjustments have a category and treatment. Annual extras and estimated consumption do
not contribute to that figure. The approved reference does not overwrite actuals or plan assumptions.

Annual Costs and Annual Bank Review share portfolio-scoped spending categories. Existing
Annual Costs group names are matched within the portfolio, ignoring case and surrounding
spaces. New groups reuse a category with the same name. Renaming or copying an Annual Costs
group preserves its category ID; the group label and monthly amount remain budget data.

Use **Apply to selected rows** to save applicable classification, category and treatment
together. An owner can create a category without adding a budget group. Each valid adjustment
links to one original booking and inherits its spending link. The original picker searches the
portfolio on demand and excludes purchases without enough remaining refundable amount.
Spending links do not change source evidence, normalization exclusions or Planning approvals.

From Annual Costs, open **Planned vs. actual**. The comparison reads the saved Annual Costs
breakdown without creating one. Month compares one month of recurring budget; year to date uses
elapsed months, including the elapsed fraction of the current month. Annual compares the full
plan and defaults the recurring table to arithmetic monthly equivalents. Household actuals include
assigned, owner-confirmed estimates once. The evidence strip links to booked and estimated
components and to unresolved rows. Comparison differences are unavailable if coverage or
classification is incomplete. Annual extras use one full-year allowance and stay outside month
and year-to-date differences. The cumulative breakdown uses net booked amounts by spending
category, with estimates identified separately. Applicable off-account annual evidence enters
completed annual totals once and is never allocated to months. PLN annual evidence uses a
year-end FX reference in other display currencies, not a fabricated booking date. The combined
total is unavailable if that conversion is unavailable.

An open calendar year can show provisional planned-versus-actual results without a Planning
approval. The comparison cutoff is a period boundary, not a claim about the last verified
statement date. In a provisional annual view, the plan still spans the full year and its
difference is unavailable; use year to date to compare the elapsed period.

**Historical comparison** shows available annual household actuals from 2023 and the current
year to date, even if a historical budget was not saved. Each saved year budget is linked
separately from the read-only 2027 plan benchmark. Monthly averages divide both components by
elapsed calendar months; incomplete observations are flagged and never extrapolated. Drilldowns
preserve the booking year, category, dates and evidence type without changing the budget.

Annual Costs can hold an explicit budget for one saved plan and calendar year. Set it with
`PUT /api/v1/portfolios/{portfolioId}/retirement/plans/{planId}/annual-costs?year=...`, providing
`monthlyByCategory` keyed by existing portfolio category IDs and `annualExtras`. Include existing
categories, using zero where needed. In an explicit budget, category amounts drive the recurring
headline; historical approved actuals remain visible but do not replace the budget. Annual extras
are independently editable for the selected year. Other years keep their original plan defaults
unless they have overrides of their own. Simulation consumes each override in that calendar year
without changing the scenario's spending-growth trajectory or its pre-retirement contribution model.

Use `PUT .../annual-costs/schedule?year=...` to set that year's `commitments`. Each item has a
`categoryId`, `label`, `frequency`, and `amount`. `MONTHLY` uses a day of the month, `WEEKLY` uses
ISO weekday numbers (Monday is 1), and `MANUAL_MONTHLY` and `EXTERNAL_MONTHLY` omit `day`.
External estimates specify `lowEstimate` and `highEstimate`. A monthly item on a nonexistent date
does not carry into another month. Commitments never create bank transactions or actual spending.
Scheduled and manual commitments can opt into matching with an exact `bookingTitle`. Matching
requires a booked recurring expense in the same category, the exact amount and currency, and
the exact due date (or the same month for a manual item). Set `bookingCurrency` and `bookingAmount`
together for native statement evidence that differs from the local-currency plan amount. Ambiguous
matches and external estimates are left unmatched.

The Annual Bank Review compensation manifest dry-run at
`POST /api/v1/portfolios/{portfolioId}/annual-bank-review/baseline-manifests/dry-run` accepts an
`id` and `compensations`. Each compensation has an `id`, explicit `evidence`, an optional
`supersede` flag, and `bookings`. Identify each booking by `account`, `statementSha256`, `ordinal`,
`bookingDate`, `signedAmount`, and `currency`. A supported group balances in one currency with
one booking on at least one side, across any months. The report lists previous review decisions,
spending links, normalization exclusions, and conflicts; matching never guesses from amounts.
To apply, POST `manifest` and the returned `previewSha256` to `/apply` under the same route.
Changed decisions require a fresh dry-run. A successful retry with the original fingerprint
returns the saved report without rewriting decisions. Closed Planning years and groups that
would replace any leg of an existing adjustment or invalidate an automatic match are blocked. Booked evidence and cash
totals are unchanged; confirmed compensation is reported as transfer, not household spending.
An exactly balanced same-currency group whose legs are all already explicitly excluded can be
confirmed without supersession only if none has a prior classification, spending link or
adjustment. All prior exclusion reasons are retained. Mixed groups are not eligible for this
exception.

The same manifest can contain `splitRefunds`. Each action has an `id`, `evidence`, optional
`supersede`, one credit identified as `refund`, and `allocations` with an `original` booking
identity and a positive `amount` for each purchase. The allocations must add up to the credit
and fit each original's remaining balance. The original bookings keep their classifications;
each portion reduces the original's spending category on the refund's booking date. The bank
still shows one booked credit. A split is blocked if it would affect a closed year, a manually
excluded set of linked bookings, or another confirmed adjustment.

Set `cancellationReason` on a split refund to exclude a fully cancelled purchase family from
normalized household comparisons. Every allocation must cover the full same-currency debit,
and the refund must balance the entire listed family. If every leg is already explicitly
excluded and none belongs to a prior adjustment, the manifest can record the cancellation
without changing any existing exclusion reason. For that case, the evidence can confirm
previously unclassified debits as spending. A mix of active and excluded legs is blocked.
Previously owner-reviewed purchases require explicit `supersede`. Apply records the refund
links and cancellation reason together; the original debit and credit amounts, dates and
statement totals stay intact.

`reviewActions` accepts individual booking changes with the same immutable evidence, action ID,
and optional `supersede`. Supply one or more of `kind`, `assignment` (`categoryId` and `treatment`),
or `normalization` (`excluded` and, when excluding, `reason`). The dry-run shows each prior
decision, assignment, and explicit exclusion. Recurring assignments need an existing portfolio
category. An `ANNUAL_EXTRA` can omit `categoryId` or use it as a descriptive label without
creating a second budget.
Individual actions cannot replace one leg of a confirmed compensation, invalidate a linked
adjustment, or change an automatic match on an unlisted booking.

For an owner-confirmed Revolut card top-up without a bank-recorded counterparty account, use an
individual `reviewActions` item with `kind: ESTIMATED_ALLOCATION` and
`estimateCoverageAccountId` set to the verified Revolut destination's registered **ledger account
ID**. Verify the destination with the owner and confirm it is a separate account in the same
portfolio with role `EVERYDAY_SPENDING`; the source must be owned by that portfolio. The original
booking must be a debit with no raw or normalized counterparty account (`null` or the exact mBank
empty placeholder `''`). The operation must be `ZAKUP PRZY UŻYCIU KARTY` and the title must be
`Revolut` or the mBank masked-card form `Revolut**1234*     /Dublin     DATA TRANSAKCJI: YYYY-MM-DD`
(case-insensitive, trimmed). The original evidence stays unchanged. The title never
triggers automatic classification. The anchor belongs to the audited decision only, not the
booking or reciprocal transfer matcher. Without an anchor, the existing exact-account estimate path
is unchanged.

For the two outstanding 2025 bookings, send a new manifest ID and two unique action IDs. Verify
each booking against the private mBank source before filling its `account`, `statementSha256`,
`ordinal`, `bookingDate`, `signedAmount`, and `currency`. Set each action's `evidence` to
`Owner-confirmed household spending allocation.` and `assignment` to the portfolio's existing
`Grocery and restaurants` `categoryId` and `treatment: RECURRING`. Do not resubmit the 176
exact-account rows. Review any prior decisions or assignments before using `supersede`; stop if
the source evidence, category, or destination cannot be verified. Send `supersede: false` unless
an intentional replacement was reviewed. An authorized operator must
run `/dry-run`, check that exactly two expected estimates appear with no conflicts, then send the
identical `manifest` and returned `previewSha256` to `/apply`. Do not relax the guard or edit
bookings if the preview conflicts. A separate statement is not needed for estimation: any
verified statement coverage or any booked row on the anchor account in the booking year blocks
new estimates and suppresses existing ones. A valid covered top-up is a resolved, non-spending
cash movement, shown as **Card top-up (destination covered)** even without a matching credit.
It contributes to transfer cash totals but is not a matched owned transfer. If the anchor is no
longer a valid household destination or its coverage is unknown, the top-up remains in review.
A suppressed top-up retains its saved anchor: bulk
review cannot reset or reclassify it, and an individual manifest action cannot remove the anchor
to turn it into booked spending. If the imported destination includes a corresponding credit,
an audited, explicitly evidenced balanced compensation group can reconcile the two legs as a
non-spending movement. The anchor itself does not match transfer legs. Classify merchant bookings
from their own evidence; estimates are not observed merchant spending.

`RENTAL_RECEIPT` requires a `rentalAssetId` from the portfolio's holdings. For a confirmed
`RENTAL_COST`, omit `rentalAssetId` (or send `null`) when the property is unknown. Annual Bank
Review shows **Unallocated** as the property assignment, not as a classification to resolve.
The booking contributes to aggregate rental operating costs, not household spending. It cannot
cover a specific property's external cash evidence and does not by itself affect statement coverage,
household comparison availability, or eligibility to close the financial year.
A confirmed refund linked to rental costs reduces operating costs on the refund's booking date.
Its originals must have the same property assignment (the same holding or all unallocated).
It is neither rent received nor a household refund.

If no original rental expense can be identified, use an audited `RENTAL_REIMBURSEMENT` credit
with owner evidence. Omit `rentalAssetId` when the holding is unknown. It reduces operating
costs, including shared/unallocated net costs when applicable. Neither an unknown holding nor
`BUSINESS_FUNDING` with `fundingPurpose: "UNKNOWN"` blocks household spending comparison. The
review shows these separately from unknown economic purpose, missing household assignments,
incomplete statement coverage, and confirmed decisions blocked on evidence.

For a single title-evidenced credit covering both rent and costs, use an audited
`MIXED_RENTAL_RECEIPT`. Set the rent's `rentalAssetId` and `rentalSplit` with positive
`rentAmount` and `reimbursementAmount` that sum to the source credit in its currency.
The immutable title can show both as currency-marked or decimal amounts, or as an explicit
addition (for example `100 + 20`). It can also start with `Rent`, `Rent payment`, `Payment for the
apartment`, or `Czynsz` and add two or more separately named, currency-marked costs (for example
`Rent + 5PLN water + 15PLN power`). Deposit and unrelated labels do not establish rent.
All those costs must sum to `reimbursementAmount`; the remainder is owner-confirmed rent.
Dates, bare day/month numbers such as `12.01` or `12.1`, invoice numbers, and repeated cost labels do not
establish component amounts. Mark an ambiguous decimal with its currency.
Set `reimbursementAssetId` only if that holding is known.
Supply `rentalPeriod` (`YYYY-MM`) only when established; do not infer it from the booking date.
The source row stays intact and both amounts are recognized once, on its booking date.
An explicitly linked external rent estimate can be replaced by the rent portion only when
the confirmed rental period and holding match.
Before changing the period of a booking linked to an external estimate, explicitly unlink the old
open-year evidence. A closed year's coverage cannot be silently invalidated.

After the supporting release and Flyway migration are in place, backfill through the audited
manifest, not by editing bookings or updating the database directly. Use a new manifest ID and
a `reviewActions` entry per confirmed cost. The following example uses synthetic evidence:

```json
{
  "id": "rental-cost-backfill-2025-01",
  "reviewActions": [{
    "id": "cost-1",
    "evidence": "Invoice confirms a rental operating expense; property not established",
    "booking": {
      "account": "synthetic-bank-account",
      "statementSha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "ordinal": 12,
      "bookingDate": "2025-03-18",
      "signedAmount": -125.00,
      "currency": "PLN"
    },
    "kind": "RENTAL_COST"
  }]
}
```

Use an authorized owner/admin session, its CSRF token, and the exact immutable booking evidence.
Keep the payload private. POST it to `/dry-run` under the manifest route above; review every match, prior decision,
spending link, and exclusion. Keep `supersede` omitted unless you have explicitly reviewed and
intend to replace an existing decision, then set it to `true` on only those actions and preview
again. Do not override closed years, transfer or adjustment protections. If a prior normalization
exclusion would wrongly hide a confirmed expense from normalized rental totals, review its reason
and explicitly request `"normalization": {"excluded": false}` with `supersede: true`.
Only with a conflict-free preview, POST `{"manifest": <the same object>, "previewSha256": "<returned hash>"}`
to `/apply`. Confirm `applied: true`, then check the Annual Bank Review rental totals and Annual Costs
household comparison. If evidence changed, stop and obtain a fresh preview.

`BUSINESS_FUNDING` requires `fundingPurpose`: `RECURRING`, `ANNUAL_EXTRA`, `CAPITAL`, or `UNKNOWN`.
Only the first two purposes contribute to the booked household funding balance. Use
`ESTIMATED_WITHDRAWAL` with an existing portfolio category, `RECURRING` or `ANNUAL_EXTRA` treatment,
and explicit confirmation in `reviewActions` for an ATM principal estimated to fund household
spending. `ANNUAL_EXTRA` here requires a category and appears only as an Annual Costs estimate.
It stays out of booked spending, variance, and Planning approval; classify any separately booked
fee normally. To move the 18 existing owner-confirmed 2024 ATM estimates, verify the 18 immutable
bookings reconcile to the owner-confirmed PLN debit total. Send assignment-only `reviewActions` with the verified category,
`treatment: ANNUAL_EXTRA`, explicit owner evidence, and `supersede: true` to replace their existing
assignments. Use `/dry-run` then `/apply` with the matching fingerprint; do not include 2026 or
alter the withdrawal classifications.
When itemized cash evidence is imported, use one audited manifest to supersede the principal
with `CASH_WITHDRAWAL` (cash movement only) and classify the itemized bookings. The manifest
clears the principal's spending assignment, with its previous value retained in the audit.
The estimate disappears rather than being added to the itemized actuals. Amount or date
similarity alone never establishes coverage.

The same manifest can carry `externalRentalCash` actions with `item` and optional `supersedeManual`.
An item identifies `holdingId`, first-of-month `month`, `purpose` (`RECEIPT`, `OPERATING_COST`,
or `HOUSEHOLD_DRAW`), `currency`, a positive `amount`, `estimated`, and explicit `evidence`.
An item is separate from imported cash and from the Real Estate model. To replace it, include
the full immutable `coveredBy` booking identity, same month and currency, with the appropriate
confirmed spending or rental classification. An imported booking covers at most one item.
The previous evidence and the replacement are audited. No evidence is created for other years.

`annualTravelEstimates` accepts `item` (`year`, positive PLN `amount`, and `evidence`) and optional
`supersedeManual`. There is one estimate per portfolio and year. Supply `sourceAccountId` when an
existing registered source is known. Omit it or pass `null` only for owner-confirmed expenses
paid outside imported accounts. Estimate amounts stay separate from observed spending and
variance, with no synthetic account, booking, or month allocation. Any imported booking or
verified statement coverage from an anchored source during the year suppresses the whole estimate:
the system cannot safely allocate the balance to uncovered months. If a formerly off-account
source is identified, attach it by superseding the estimate in a new guarded manifest; unrelated
imports never suppress unanchored evidence. The dry-run shows whether it is suppressed and
rejects changes for a closed Planning year.
An incorrectly assigned source can be removed with `supersedeManual: true` and fresh evidence
that the expense was paid off account, but only if the old source has no relevant verified
coverage or bookings. A covered source cannot be removed or replaced.

`OUTSIDE_BUDGET` is an explicit Bank Review spending treatment. It keeps booked payments and
refunds visible in cash totals and in their own comparison row, but out of household variance,
the approved recurring baseline, and staging into Planning. A category is optional for this
treatment; it is not inferred from an unassigned booking.

Valid refunds, reimbursements and reversals count on their booking dates. The comparison uses
booking-date FX into the plan's display currency and marks affected totals unavailable when rates
are missing. Normalized actuals respect explicit normalization exclusions and their linked
booking families; excluded activity remains in factual Bank Review. The comparison does not
annualize partial coverage, hide unassigned spending, treat unclassified outflows as actual
spending, or modify plans and approvals.

Use audited `CATEGORY_REIMBURSEMENT` only when the owner has confirmed a household spending
category and treatment but no individual original can be identified. A `reviewActions` entry
requires the immutable `booking`, explicit `evidence`, and `assignment` with `categoryId` and
`treatment` (`RECURRING` or `ANNUAL_EXTRA`). A credit reduces spending; a debit correction
increases it. Neither is earned income or a gross purchase. Do not create an original link.

Unallocated recurring plan amounts stay in planned totals but have no category actual or
variance. Recurring booked drilldowns remain available when purchases and refunds net to zero.
For a split refund in a normalized spending drilldown, Bank Review keeps the full factual
booking visible and shows the credit allocated to the selected scope in the comparison currency.
Linked refunds inherit category and treatment from their original purchases. Follow the links
in an exception group to edit the originals, even when they were booked in another year.

Use **Annual Bank Review → Import** to preview the existing account, currency, exact statement
dates, new bookings and duplicates. Preview does not register accounts or write bookings.
If a later import changes the preview, review the updated counts and confirm again before
any bookings are added.
Overlaps are accepted only if the shared booking occurrences and balances match verified evidence;
conflicting or unverified overlaps stop import, as do repeated bookings whose identities cannot
be matched in running-balance order. Duplicate occurrences keep their first statement
identity and retain a source-ordinal link from the later statement for manifest lookup. New
occurrences keep their ordinal in the source file. Coverage is the union of
verified dates per account: it leaves gaps visible and does not use booking dates as statement
boundaries.

Review the remaining budget exceptions or leave genuinely ambiguous bookings unresolved.
Accepting a rule group applies only to bookings in the previewed transaction filters, across
all pages of those results. Use
**Advanced details** for factual cash, funding, account administration and Planning year closing.
Separate recurring household spending, annual extras, rental operations, outside-household
activity, and internal or compensating transfers. Keep rental and business funding out of booked
ordinary household income. Annual extras use one plan amount regardless of descriptive category;
the normalized total reduces the remaining budget. The result is provisional when evidence is
incomplete; off-account estimates are not booked cash. Factual bookings establish observation even
if every booking in the period is excluded: normalized actuals can be zero while verified
statement coverage is still incomplete.

For transfer-based estimates, only owner-confirmed allocations to uncovered owned accounts
qualify.
Register the destination with its booking currency and an owned role such as **Everyday
spending**. Mark **Expect statements** if that account should count toward coverage completeness.
Select only the confirmed outflows, choose the estimate classification, then check **Save spending
link** and select a category and treatment to save both decisions together.
Verified reciprocal transfers are excluded; unresolved allocation decisions remain in review.

Owners can combine direction, statement account, counterparty account/name, title or normalized
merchant, statement operation, booking currency and absolute amount bounds in **import rules**.
All populated conditions must match. Amounts are inclusive by default; the minimum can instead
be exclusive. Text matches normalize Unicode, Polish letters, case and whitespace. Matching titles
also ignores explicitly labeled bank date suffixes; merchant mode additionally recognizes a small
set of aliases. Source statement fields are unchanged.
Selection in the transaction workspace can suggest shared conditions without creating a rule.

Rules may set economic classification, spending category, budget treatment, rental holding or
funding purpose. Outputs must be compatible with the booking and domain classification; a rule
cannot invent an owned transfer, adjustment, compensation or confirmed estimate. Recurring
spending needs a category; annual extras and outside-budget spending can be linked by treatment
alone. Existing owner decisions and evidenced relationships, including adjustments, precede
import rules. An adjustment inherits spending treatment from its evidence-linked purchase(s).
A registered purpose needs an account and an exact title or operation; it precedes exact
counterparty account and title rules without amount bounds, then other scoped rules. Within
each tier, more matching constraints take precedence; exact text outranks prefix, then
substring, at the same condition count. A title, counterparty name or amount alone must not
classify bookings, and conflicting equally specific rules leave a booking for review. Existing
rules that are too broad no longer apply automatically. Application provenance, explanations
and conflicts are recorded against the original booking.

Saving a rule affects newly imported bookings, not existing rows or reimports. Remembering a
confirmed spending group requires explicit selection and common exact evidence: source account,
direction, currency, title, operation and external counterparty. For an explicit historical year,
preview existing rule groups or use the advanced editor to preview a new scoped rule. Preview
shows proposed outputs alongside current decisions, skipped rows and totals by booking currency.
Apply requires the unchanged preview and an open Planning year. It records the actor and rule
even if the rule was not enabled for future imports. Owners can still make manual corrections.

### Preview recipes for the household baseline

In **Annual Bank Review → Spending categories and import rules**, select the registered
**Statement account** that supplied the evidence. Set **Direction** to `OUTGOING`,
**Classification** to `SPENDING`, and **Booking currency** to `PLN` for the PLN bookings below.
Use `EXACT` for **Title or merchant** and **Statement operation**; leave **Match known merchant
aliases** off. Copy the exact, owner-verified title/descriptor and operation from local statement
evidence; do not copy private booking data into this guide. Use one preview per distinct account,
title and operation combination. Where present and stable, also enter the exact verified
counterparty account/name. Do not substitute a processor's account or name for evidence of the
underlying purchase.

| Policy | Positive evidence to require | Budget treatment |
| --- | --- | --- |
| GYMSPACE | Exact descriptor confirmed as a personal training purchase and exact `BLIK ZAKUP E-COMMERCE` where verified. A missing counterparty account is fine only with the registered statement account and both exact fields. | `ANNUAL_EXTRA`, no amount bounds. Optionally choose an existing education/training category as a label. |
| Allegro / InPost | Exact descriptor verified as an eligible outgoing retail purchase, plus exact operation. Observed candidates: Allegro `BLIK ZAKUP E-COMMERCE` or `ZAKUP PRZY UŻYCIU KARTY`; InPost `BLIK ZAKUP`. These operation labels alone do not establish retail purpose. | Two otherwise identical rules: `ANNUAL_EXTRA` with **Minimum amount** `500` and **Strictly above minimum** checked; `RECURRING` in the existing daily-shopping category with **Maximum amount** `500` and no minimum. |
| School | Verified school's exact counterparty account and separate exact titles and operations for approved tuition and school lunches. Generic transfer or school-only text is not enough to distinguish fee types. | `RECURRING` in the existing school category. No rule for trips, supplies, extracurriculars, or other education payments. |

Click **Preview matches in [year]**, not **Save for future imports** or **Apply previewed
matches**. Check every candidate against the statement evidence, including skipped rows and
known negatives. Repeat for each available year before considering future use; the on-screen
preview lists only the first 100 detail rows, so do not approve a rule based on a truncated list.
Keep the same verified conditions for later months. If a descriptor changes or any required
field is missing, leave that booking in review rather than widening the rule.

Incoming payouts and corrections do not match outgoing purchase rules. Financing and unrelated
processor debits must differ in at least one required field. The rule form cannot inspect
invoices, certify registration purpose, or distinguish two rows with identical matching fields
but different true purposes. **Registered purpose** is an explanation, not a separate booking
check. If financing, payout, or an unrelated processor can share the same exact evidence,
do not use that recipe for automatic classification; use individual review. Link a verified
refund to its original booking(s) so it inherits their treatment, even in another month.
An unlinked incoming row stays outside this recipe; never classify it as a refund by name,
operation or amount alone. Owner decisions remain protected.

## Forward simulation boundary

The saved plan retains its original `startYear`, `ageAtPlanStart`, retirement assumptions, and event
definitions. Before a future plan becomes reviewed, Retirement prepares its economic starting state
from the current Investment and Long-Term public contracts. Reviewing/rebaselining the plan freezes
that normalized starting state together with Retirement-owned assumptions and event definitions.

A `ForwardSimulationContext` derives the current calendar boundary and uses the economic starting
state belonging to the selected projection. It never rebuilds today's portfolio by replaying old
simulation years and never silently substitutes newer live source-domain state into an older
reviewed state.

The effective age is:

```text
ageAtPlanStart + (as-of calendar year - planStartYear)
```

The context distinguishes the current partial year from the first complete projected year. Past events
are excluded from the full forward-year event list, current-year events are carried separately for the
bridge, and future events remain in the rebased assumptions. Future assumptions preserve retirement,
pension, contribution, return, spending, reserve, and funding settings. A plan beyond its configured end
age is rejected; an as-of year at the horizon has no complete projected-year assumptions.

This context is the foundation for later rebasing of scenarios and decision analyses. It does not perform
annual rollover. The bridge keeps its input economic snapshot immutable and returns a separate projected
year-end state for the first complete projected year, preventing current-year contributions and events
from being applied twice.

## Forward-consumer architecture

Future-facing Simulation consumers use one `ForwardSimulationInput` per request:

```text
frozen history
    -> normalized economic facts
    -> current-year bridge
    -> first full projected year
    -> canonical annual simulator
    -> scenarios, charts, and decision analyses
```

A source-domain change therefore has an explicit lifecycle:

```text
source state changes
    -> Live state changes
    -> user reviews/rebaselines the plan
    -> updated canonical plan
    -> new future projection
```


Base, Conservative, and Optimistic scenarios share the same bridged profile and remaining event set;
only scenario settings diverge in projected years. Sustainable Spending, Sensitivity, and Retirement
Timing use the same rebased assumptions. None replays past contributions, events, returns, or funding.

## Automatic annual timeline progression

`AnnualPlanningRolloverService` advances reporting state from the application calendar. Calendar
progression is synchronized automatically when the Simulation page is opened and after a planning
year is closed. For each existing year before the calendar-current year it creates missing
historical accounting-derived values and exposes the year for review. It never closes a year
automatically, even when the normal historical completeness rules are satisfied. The
calendar-current planning year is created when absent; this does not depend on whether the previous
year has been reconciled. Users do not manually synchronize planning years.

Calendar progression changes the forward simulation boundary. Closing a planning year changes
historical reporting state. Neither operation replays prior simulation years. Closed actuals are
immutable reporting data and are never used to reconstruct the live `InvestmentProfile` or the
forward simulation input. Reopening is an explicit historical correction operation and does not move
the simulation boundary backward.

The temporal model is therefore:

```text
historical years  -> frozen/reporting
current year      -> live derived state
canonical plan   -> planning decision and simulation inputs
future years      -> canonical annual simulation from that plan
```

The Simulation Plan vs Reality section presents an unclosed past year as **Needs review**, with a
link to its planning-year detail. A closed year is shown as **Actual**. Historical year closure
remains an explicit review action; calendar progression only creates review eligibility. Normal
calendar advancement and creation of the new current-year row are automatic and invisible to the
user. Multiple existing past drafts are listed for review.

## Accounting comparison

Historical review compares only the market metrics for which Investory has a trustworthy source:
year-end market assets, market income, net portfolio withdrawal, and compounded market return. For a
calendar year `Y`, the start boundary is the exact December closing value for `Y-1` when available,
and the end boundary is the December closing value for `Y`. Gross deposits and withdrawals remain
accounting facts; Planning derives `netContribution = max(deposits - withdrawals, 0)` and
`netWithdrawal = max(withdrawals - deposits, 0)`. Thus internal movements are not presented as
retirement withdrawals. Values are compared in canonical planning currency before display conversion.
Monetary differences use a `0.01` tolerance; return differences use `0.00000001`.

Core spending, discretionary spending, safe reserve, equity, total net worth, and aggregate passive
income remain manual/planning-only or unavailable for historical accounting comparison because the
current code does not provide equivalent historical sources for them. A missing source is shown as
unavailable, not estimated from simulation projections or today's portfolio. Differences inform
review but do not block close and never overwrite either side. Closed-year comparisons are current
read-only comparisons against the accounting view; the frozen planning snapshot remains unchanged.

Past events are excluded by the forward boundary, current-year events are applied only by the
current-year bridge, and future events remain in the annual simulator. At the next calendar year,
the previous bridge effects are outside the forward event set and cannot execute again.

## Calendar and age anchor

Saved plans retain their temporal anchor:

```text
currentYear = application clock year
currentPlanningAge = ageAtPlanStart + currentYear - planStartYear
retirementYear = planStartYear + retirementAge - ageAtPlanStart
age(year) = ageAtPlanStart + year - planStartYear
```

New plans may default their `planStartYear` to the current calendar year. Opening or editing a saved plan
never moves its anchor.

The Plan Editor exposes plan start year and age at plan start as the editable temporal anchor. Current
planning year and current planning age are read-only values derived from the application `Clock`.
Retirement age remains an editable absolute age boundary and its calendar year is shown as
`startYear + retirementAge - ageAtPlanStart`. Save As copies the source plan's temporal anchor rather
than silently creating a new current-year anchor.

Historical years from the plan start through the year before the current year are shown as
`NEEDS_REVIEW` until they have a planning record. The explicit **Prefill historical years from
Investory** action creates those records and derives only data available from canonical portfolio and
Long-Term readers. It never overwrites closed or manually entered values. Missing facts remain
manual/unavailable; the current year remains live and future years remain projected from the current-year
bridge.

When a historical draft is populated, the same complete-calendar-year rule applies: missing or
duplicated months leave annual market metrics unavailable. With twelve calendar months, Market return
is still unavailable when any monthly return is missing.

## Currency and presentation

Planning monetary values are stored in canonical USD/base representation. The planning UI converts only
at the presentation boundary using the application FX service:

```text
canonical amount -> selected display currency -> UI
UI amount -> canonical amount -> planning command
```

PLN is the default display/input currency; USD and EUR are also supported. Display currency changes do
not change canonical stored values. Ratios remain ratios and are not currency-converted. Normal money is
shown with natural grouping and up to two decimals; normal percentages are shown as percentage points to
one decimal place.

## Accounting isolation

```text
Accounting facts -> InvestmentProfile -> Planning / Simulation
```

Planning is downstream. It reads accounting and long-term assets but does not create transactions,
rebalance portfolios, or persist simulated transfers as real activity.

## Retirement boards and projection boundary

Simulation owns plan configuration, starting position, the selected scenario outcome, and the raw
yearly planning timeline. Analysis owns interpretation: cross-scenario comparison, charts,
sensitivity, spending flexibility, and retirement-age flexibility.

Both boards consume one `RetirementProjection` prepared by `RetirementProjectionService`.
That boundary preserves the forward-input and current-year bridge semantics. Analysis derives its
baseline data from this completed context; it must not create a separate base projection pipeline.

## Plan provenance

A saved retirement plan has a stable identity, mutable assumptions, and an event collection. The
canonical projection service combines the saved plan with current normalized facts and the selected
runtime scenario. Sandbox overrides are transient and are never saved as plans.

```text
Portfolio
   └─ Retirement plan [assumptions + events]
       └─ Retirement projection [facts + plan + scenario]
```

Planning-year records store annual review state and values as one aggregate JSON state. They are
separate from accounting reconciliation and never become simulated transactions. Stored assumptions
use canonical currency values; display currency only formats the result.

`SimulationAssumptions` is the active application model. Persisted plan rows cross into that model
only through `SimulationAssumptionsPersistenceMapper`. This mapper owns nullable database defaults and the serialized
funding-order and expense-profile formats. Runtime, editor, and timeline changes use the named
`SimulationAssumptions.toBuilder()` copy boundary; new positional construction outside the assumptions
type and persistence mapper is not part of the supported architecture.

The economic snapshot is not a copy of source-domain tables. It contains only normalized planning
inputs required by Retirement. Investment and Long-Term remain the owners of how those values were
derived.

## Plan progress and year in review

For a closed year, Plan Progress is an independent boundary comparison:

`reviewed Actual NET_WORTH at 31 December Y - frozen baseline NET_WORTH for Y`.

Each point keeps its own plan reference and expected value. Points are independent boundary
measurements, not yearly deltas to sum: the latest comparable point is the historical Plan Progress
headline. Missing Actual or baseline net worth makes that point unavailable; `MARKET_ASSETS` is
not a fallback. Investment internals remain outside Simulation. Investment performance and other
unattributed effects remain inside an explicit **Other changes** residual in Year in review; the
planning layer does not reconstruct or attribute historical investment activity.
