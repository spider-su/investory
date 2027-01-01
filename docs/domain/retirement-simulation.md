# Deterministic retirement planning and simulation

## Aggregate planning buckets (current model)

Retirement simulates four immutable aggregate planning buckets: **Cash, Bonds, Equities, and
Real Estate**. Investment and Long-Term provide the reviewed/frozen starting state; Retirement
does not simulate individual holdings, bond ladders, rental contracts, maturities, or tax lots.

Each projected year applies annual returns/growth to opening bucket balances, then uses cash income,
costs, Cash withdrawal, Bonds
withdrawal, Equities withdrawal when enabled, emergency Bond withdrawal below the reserve floor,
Real Estate withdrawal only after all liquid buckets reach zero, then positive equity-gain transfer
to Bonds up to the calculated safe-reserve floor. This is a deterministic annual approximation:
opening balance, annual return or growth, withdrawals and transfers, then expected ending balance.
It does not model monthly cash flows or average balances.
Cash has zero yield and is never auto-refilled. Bond return stays in Bonds; equity return stays in
Equities unless the harvest policy moves an eligible share to Bonds. Remaining balances carry into
the next year. `UNFUNDED` is recalculated per year and is not sticky.

The safe-reserve target uses recurring funding need only:

```text
reserveFundingNeed = max(0, recurringSpending - reliableRecurringIncome)
safeReserveTarget = safeReserveYears × reserveFundingNeed
```

One-off events affect the current year's funding gap, but one-off expenses do not inflate the
multi-year reserve floor.

Current and historical review keeps Plan and Actual separate. Actual bucket values may include
manual activity or external cash and may become the next reviewed baseline; they are not forced to
reconcile to projected mechanics.

Retirement planning consumes normalized economic contracts and freezes them into four aggregate
planning buckets: **Cash, Bonds, Equities, and Real Estate**. Source domains own the current factual
composition of those buckets; Retirement owns how the frozen aggregate balances are projected,
reinvested, transferred, and consumed by the plan.

Retirement does not consume concrete holdings. Investment and Long-Term remain responsible for
current valuation, source-domain tax/return facts, rental contracts, individual bonds, maturities,
and instrument identity. At the Retirement boundary those details are normalized into the economic
starting values and planning assumptions required by the deterministic bucket engine.

The core temporal rule is:

```text
HISTORICAL -> reviewed facts only
CURRENT    -> live/current facts + projected remainder -> expected year-end state
PROJECTED  -> current expected year end + frozen plan assumptions + selected scenario
```

`ForwardSimulationContextFactory` is the sole owner of the temporal boundary. It resolves the
as-of year, current planning age, first projected year, current-year events, and rebased future
assumptions. The deterministic simulator receives that resolved baseline year explicitly; it never
reads the system clock. Therefore the same profile, assumptions, baseline year, and scenario always
produce the same result.

## Ownership and dependency direction

```text
Retirement/Simulation -> Long-Term public API
Retirement/Simulation -> Investment public API
```

Retirement owns lifecycle assumptions, generic flow aggregation, funding gap, bucket transitions,
funding priority, Bond transfers from eligible Equity gains, timeline, and reporting. Long-Term Assets
owns the factual/current composition and economics of bonds, cash reserves, real estate, and rental
contracts. Investment owns the factual/current brokerage/investment state. Neither asset module
depends on Retirement.

Taxes and source-domain costs are reflected when source facts are normalized into the reviewed
baseline. Future Retirement projection does not replay individual bond maturities, rental contracts,
or holdings. It carries forward aggregate bucket balances using the frozen planning assumptions.

Economic return remains distinct from cash income. Rental cash income, employment, pension, events,
and any explicit bond cash payout are spendable flows. Bond bucket return and Equity return normally
change capital value and do not reduce the funding gap directly.

The public contracts form an anti-corruption boundary. Retirement must not inspect whether capital
came from an ETF, brokerage cash position, individual bond, cash reserve, property, rental contract, or
another implementation-specific source. The owning module converts those details to economic meaning
before the Retirement boundary.

Conceptually the boundary exposes normalized planning information such as:

```text
balances
cash flows
reserve
capital available for withdrawal
requested / actual withdrawal
ending capital
```

Exact Java records may be narrower and split by responsibility. This is a semantic contract, not a
requirement for one universal DTO.

## Inflation and growth spreads

Inflation is the economy-wide nominal baseline. A saved plan stores rental and spending growth as
spreads relative to that baseline, not as independent nominal rates:

```text
effective rental growth  = inflation + rental growth spread
effective spending growth = inflation + spending growth spread
```

For example, inflation `+2.5%`, rental spread `+0.5%`, and spending spread `+1.5%` produce
nominal rental growth of `+3.0%` and nominal spending growth of `+4.0%`. Negative spreads are
valid when the effective multiplicative rate remains at least `-100%`.

Simulation executes one prepared set of assumptions. Analysis may prepare alternative assumptions
before calling Simulation; scenario selection is not a branch inside the yearly engine. Physical
plan columns retain their legacy `*_growth_rate` names for compatibility, but their values are
spreads.

### Scenario overlay

Scenario selection is a runtime overlay on the saved plan. Historical and current rows
remain factual; only projected rows use the overlay. Active projected modifiers are inflation,
rental growth, spending growth, Bond return, and Equity return. The BASE Bond yield is derived
from the frozen Bond capital and the source Bond period active at the explicit planning baseline
year when a return period is available. Period list order is irrelevant. The selected
scenario's fixed-income delta is then added. If no source capitalized period is active, source
Bond mechanics do not receive an arbitrary first-period return; allocation-only/synthetic Bond
state uses the selected scenario fixed-income rate as its fallback.

Cash return is retained only for persisted-plan compatibility and is ignored because Cash has a
canonical 0% yield. `otherReturnRate` is retained only for compatibility. Real Estate growth uses its
frozen planning growth rate and opening capital. Scenario selection never writes the saved plan.

All Retirement monetary values are stored and calculated in the portfolio `local_currency`. The
Investment module may report in its `base_currency` (currently USD); Retirement converts those
incoming values to `local_currency` immediately at the module boundary using the current FX rate.
Long-Term and Profile values already use `local_currency` and pass through unchanged. Retirement
pages always show `local_currency`; request parameters cannot switch the module into a second
currency. Plan assumptions, events, baseline snapshots, and reviewed planning-year values are all
local amounts. The one-time data migration converts existing stored amounts using the current FX
rate and records the conversion in `retirement_currency_conversions` so it cannot be applied twice.
Neon was converted on 2026-10-01 at USD/PLN 3.845. When `V01.022` runs there, the recorded
conversion makes the migration skip those already-converted rows and let Flyway record the version.

## Planned cash flows

The generic flow contract is:

```text
PlannedCashFlow(id, category, direction, cadence, amount, effectiveDate, source)
```

`direction` is `INCOME` or `EXPENSE`; `cadence` is `MONTHLY`, `ANNUAL`, or `ONE_OFF`; `source` is
`ACTUAL` or `PROJECTED`. `category` is reporting metadata only. Employment is an ordinary planned
income flow while working and is absent after employment ends. Pension, rental, bond income, living
costs, events, and vacations use the same contract.

For any period:

```text
periodIncome  = all applicable income
periodExpense = all applicable expenses
netCashFlow   = periodIncome - periodExpense
fundingGap    = max(-netCashFlow, 0)
surplus       = max(netCashFlow, 0)
```

For a full year this becomes:

```text
12 * monthlyIncome - 12 * monthlyExpense
+ annualIncome - annualExpense
+ eventIncome - eventExpense
```

The same aggregation service handles annual, quarterly, and partial periods. Actual flows replace
projected flows with the same stable identity and covered date; they are never added twice.

Future simulation uses projected flows only. Review uses actual flows through the review date and
projected flows for the remaining period.

## Planning buckets

Future Retirement projection uses four aggregate buckets:

| Bucket | Role | Planned yield | Spending priority | Automatic transfer |
| --- | --- | ---: | ---: | --- |
| Cash | immediate spending liquidity | `0%` | 1 | none |
| Bonds | defensive capital | frozen bond planning yield | 2 | eligible Equity gains |
| Equities | growth capital | plan Equity return assumption | 3 | retained own return |
| Real Estate | last-resort capital | frozen planning growth | 4 | none |

Rental income is a cash flow produced by the Real Estate economic state; property value is capital.
The two must not be conflated.

Every yearly bucket result exposes, conceptually:

```text
startValue
returnOrGrowth
netTransfer
withdrawal
expectedEndValue
```

Derived end values are simulation output and are not persisted as plan inputs.

### Cash

Cash is deliberately simple:

```text
cashReturn = 0
cashEnd = max(0, cashStart - cashWithdrawal)
```

Cash is consumed first and is **not automatically refilled** by Bonds or Equities. Any remaining Cash
carries into the next year unchanged. During a year review the user may record an Actual cash balance
different from Plan. That variance is accepted as reality rather than reverse-engineered by the
simulator, and an explicitly reviewed/rebaselined value may become the next frozen starting state.

### Bonds

Bonds are an aggregate defensive bucket. Retirement does not distinguish coupon, interest, and
principal when funding a deficit: available Bond capital is spendable after Cash.

Bond cash payout and Bond capital return are separate normalized facts. The frozen profile planning
snapshot may contain source-derived bond periods, maturity dates, tax rates, and interest treatment.
`FrozenBondCashFlowProjection` evaluates those immutable details using Dec 31 of the explicit
planning baseline year for the source-derived capitalized yield; no system clock is used. A
An income period contributes spendable cash and does not add that income to Bond principal. A
return period contributes no cash income and its applicable net return is represented by
Bond capital return. Mutable Long-Term services are never consulted during forward simulation.

```text
bondsBeforeSpending = bondsStart + bondReturn
bondsAfterSpending = max(0, bondsBeforeSpending - bondWithdrawal)
bondsExpectedEnd = bondsAfterSpending + bondTransfer
```

Unused Bond capital is considered reinvested automatically and becomes the next year's Bond start.
Cash-paying bonds retain their frozen yield across maturities. Spending consumes Cash first,
then reduces bond principal pro rata; subsequent payouts scale with remaining principal.
Only an explicit draft changes the allocation at the end of the source maturity year, after
spending. Excess goes to Cash; increases use available Cash only. The funded amount earns
the edited yield from the next year onward. Replacement expiration is handled manually in
Long-Term. No redemption or rollover is income, and forecasts never activate holdings.
Future Retirement does not maintain an individual bond ladder. Long-Term detail is used only to
derive the reviewed starting capital and planning yield. The legacy `targetValue` carried on
aggregate bucket records is not a reserve policy; reserve protection uses the year-specific
calculated floor above.

### Equities

Equities are the growth bucket:

```text
equityReturn = equitiesStart * equityReturnRate
equitiesBeforeRefill = equitiesStart + equityReturn
```

Positive eligible Equity gain may transfer value to Bonds toward the calculated safe-reserve floor.
The transfer is internal capital movement, not cash income:

```text
eligibleGain = max(0, equityReturn)
harvest = eligibleGain * equityGainHarvestRate
safeReserveTargetAmount = safeReserveYears * max(0, annualSpending - reliableRecurringIncome)
bondTransfer = min(harvest, max(0, safeReserveTargetAmount - bondsAfterSpending))
equityTransfer = -bondTransfer
```

The existing minimum-return threshold gates whether harvesting is permitted. Any unharvested gain
remains invested in Equities. Equity principal is consumed for spending only after Cash and Bonds,
subject to the configured emergency/withdrawal policy. `allowEmergencyEquityWithdrawal` controls
whether Equities may be consumed before the soft reserve floor is breached; when disabled, the
engine skips Equity withdrawal and uses emergency Bonds, then Real Estate.

The safe reserve is a soft Bond floor, recalculated for every simulation year. Reliable recurring
income is rental income, spendable Bond cash income, pension, and applicable employment income.
One-off income, investment returns, internal transfers, and asset appreciation are not recurring
cash income. If recurring income covers spending, the funding need and reserve target are zero.

`annualPreRetirementContribution` is external annual investment capital. Before retirement it is
prorated for a partial year and added directly to Equities. It is not sourced from Cash or
Employment income and is counted once.

### Real Estate

Real Estate is the final capital source. Rental income participates in ordinary cash income, while
property capital is preserved until the liquid buckets are exhausted:

```text
sell Real Estate only when Cash == 0 and Bonds == 0 and Equities == 0
```

Retirement reduces aggregate Real Estate capital only; it does not choose or sell individual
properties.

The Conservative scenario may release a fixed 20% of aggregate Real Estate capital when the remaining
funding gap reaches that bucket. Proceeds first cover the gap; any surplus is transferred 70% to Bonds
and 30% to Equities. This is an aggregate planning adjustment, not a selection of one apartment or an
instruction to transact.

## Capital projections

The conceptual capital result contains:

```text
year, startValue, annualIncome, annualReturn,
availableForWithdrawal, requestedWithdrawal, actualWithdrawal, endValue, source
```

`annualIncome` is a cash flow and enters aggregation. `annualReturn` changes capital value only and
does not reduce the funding gap. The owning module decides availability, withdrawal, and end value;
actual withdrawal cannot exceed availability or value.

Long-Term decides maturity, redemption/reinvestment, tax, income and availability. Its annual
planning boundary exposes a non-consuming `quote` containing current-year cash flows and capital
available for withdrawal. `plan` is the single committed transition: it applies the request,
reinvests unused maturity capital, and returns the only valid `endState` for the next year.
Retirement may quote once and execute once; it never uses quote state as a future state. It returns
ordinary annual income flows, explicit reserve transfers, actual capital provided, end capital,
and its next state. Retirement does not construct source-asset inputs or inspect maturity rules.

Investment is a black box. Simulation sees no equity, fixed-income, market-cash, allocation, or
portfolio internals.

The same rule applies to Long-Term. Simulation sees no rental-contract implementation, bond terms,
cash-reserve implementation, property subtype, or persistence model. Those details remain inside
Long-Term.

## Plan input snapshot

Current state and reviewed future plans deliberately use different lifecycles.

The current page reads live normalized contracts from Investment and Long-Term. When the user
reviews/rebaselines a plan, Retirement stores the normalized economic values required by the
simulation on that saved plan. Future simulation consumes the saved baseline rather than re-reading
today's source state.

```text
Investment public API ----\\
                            -> normalized economic state
Long-Term public API -----/              |
                                         v
                               saved plan baseline
                                         |
                                         v
                                  annual simulator
```

Changing a market position, valuation, rental contract, bond, or other source record therefore
changes CURRENT immediately but does not change the saved FUTURE baseline. Incorporating the new
source state is an explicit review/rebaseline operation that updates the plan baseline.

Reviewed Long-Term economics are persisted as an opaque normalized planning snapshot. This includes
the year-aware cash-flow and return inputs needed to reproduce the reviewed result; Retirement does
not calculate bond tax, interest, maturity, rental-contract, or property rules. Future effective-dated
tax-policy changes apply only when a new baseline is reviewed. They do not retroactively alter an
existing reviewed snapshot.

The snapshot is planning provenance, not duplicated domain ownership. It stores only the economic
inputs required by Retirement, never source-domain entities or enough internal structure to
reimplement Investment or Long-Term calculations.

## Annual orchestration

Each projected year is evaluated from scratch from the previous year's end state:

1. start with Cash, Bonds, Equities, and Real Estate balances;
2. apply Bond, Equity, and Real Estate return/growth to their opening balances;
3. aggregate ordinary cash income and annual costs;
4. calculate the remaining funding gap;
5. withdraw Cash;
6. withdraw Bonds only down to the safe-reserve floor;
7. withdraw Equities when policy allows and a gap remains;
8. withdraw emergency Bonds below the floor when Equities are exhausted or unavailable;
9. withdraw Real Estate only after Cash, Equities, and all Bonds are exhausted;
10. if eligible positive Equity gain remains, transfer value to Bonds toward the safe-reserve floor;
11. calculate end values for all four buckets;
12. record any amount still unfunded;
13. carry the end values into the next year.

The canonical spending priority is therefore:

```text
cash income -> Cash -> Bonds above floor -> Equities -> Bonds below floor -> Real Estate -> unfunded
```

`RESERVE_AND_HARVEST` is the only implemented funding strategy and the default. Persisted
`SIMPLE_WATERFALL` values normalize to it for backward compatibility. `fundingOrder` remains only for
API/storage compatibility; caller-provided order is ignored and the fixed sequence above is used.

Bond transfer is the reverse capital-maintenance path:

```text
eligible Equity gain -> Bonds (up to safe-reserve floor)
```

The developer table shows this as a signed `Transfer`: Bonds receive `+X` and Equities show
`-X`. Internal transfers conserve value:

```text
sum(all bucket net transfers) = 0
```

For every applicable consecutive pair of projected rows, the authoritative bucket identity is:

```text
Expected end = Start + Return + Net internal transfer - Withdrawal
ExpectedEnd(year N) = Start(year N+1)
```

### Current/live and projected boundaries

`CURRENT`/`LIVE` has two distinct boundaries. The opening value is the current factual bucket
balance. The bridge projects remaining-year spending and funding with the authoritative simulator.
It applies the plan's full-year fixed-income return to the opening Bond balance, adjusting the
simulated end balance for the difference from its remaining-period return while preserving
withdrawals. Source Bond cash income remains a separate spendable cash flow. The bridge also applies
the plan's full-year Equity return to the source-owned Investment base when available. This is why
`Cash now` can be higher than `Expected year end`; the difference is the remaining current-year
cash use after income.

The first `PROJECTED` year opens from those expected current-year end values. Each projected year
applies the scenario return assumptions, signed internal transfers, and external withdrawals;
its expected end is the next year's start. Current factual balances are never presented as if they
were final current-year balances.

The continuity identities are:

```text
CurrentExpectedEnd(bucket) = FirstProjectedStart(bucket)
ProjectedEnd(year N, bucket) = ProjectedStart(year N+1, bucket)
```

Cash is not automatically refilled. Remaining Bonds and Equities are automatically reinvested under
the same frozen assumptions.

`UNFUNDED` is a **per-year result**, not a sticky failure state. Every subsequent year reevaluates
income, returns, events, and all available bucket balances. A later year may recover if new resources
become available.

Example: monthly income 2,000, monthly expense 2,500, annual expense 1,000, annual income 600,
and a 200 one-off expense gives:

```text
netCashFlow = 12*2000 - 12*2500 + 600 - 1000 - 200 = -6600
fundingGap = 6600
```

That `6600` gap is then funded in bucket priority order.

## Lifecycle and reviews

Working years include employment flow and no retirement spending. Employment is zero after
retirement. Pension starts only at its configured date. One-off flows remain active in both phases.
Spending starts at retirement and grows only afterward. Forward rebasing carries accumulated
retirement spending instead of resetting it. This is deliberate: `annualLivingExpenses` and
`annualDiscretionaryExpenses` represent retirement spending, not a household budget before
retirement.

Saved plans may describe monthly living costs with named cost groups. Group allocations are stored
per plan and calendar year; creating a year copies the prior year's groups, which can then be edited
independently. They allocate the plan's monthly living-cost amount; editing groups does not change
`annualLivingExpenses`. The plan's existing `annualDiscretionaryExpenses` remains the separate
additional annual cost; it is not copied into the group table. After a closed year has an approved
Core Spending value, any approved monthly amount above that year's assigned groups is shown as
**Other** until the user distributes it among groups. Annual amounts are converted to monthly
display values with two decimal places and half-up rounding.

Long-Term supplies rental and fixed-income flows through its public planning API. Rental values in
the current-year bridge are canonical facts; the next projected year is produced by the Long-Term
contract/period projection and effective growth rules, so it need not equal a naive rounded
`current × (1 + growth)` calculation. Cash income
(rental, bond interest, employment, pension, and events) funds spending; investment return changes
portfolio value and is not cash income. Bond interest, maturity moved to reserve, and maturity used
directly for a funding gap are separate events. Rental growth,
interest treatment, tax, maturity and Long-Term valuation are owned by Long-Term. Capitalized
interest is not a cash-flow income source.

## Canonical timeline

`PlanningTimeline` is the application-facing plan representation:

```text
immutable historical facts
    -> current live state
    -> saved plan baseline
    -> future deterministic projection
```

Closed historical rows are immutable facts and are never re-simulated. Draft historical rows may
be refreshed or corrected and remain `NEEDS_REVIEW` when facts are unavailable. The current-year
bridge is explicit: actual state plus projected remaining current-year flows and returns produces
the expected year-end state exactly once; that state starts the first future row. The timeline
begins at the configured plan start year and includes missing historical rows explicitly.

Sandbox uses the same deterministic engine with an alternate prepared input. It may override
planning-bucket starts and yields without mutating Investment or Long-Term source data. At minimum,
Sandbox may override Cash start, Bond start/yield/target, Equity start/yield, Real Estate start, and
rental cash income. When Sandbox is disabled, the saved plan baseline is authoritative.

Sandbox changes the what-if starting state or baseline without changing the saved plan, CURRENT, or
HISTORICAL facts.

Analysis is scenario/risk evaluation that prepares inputs; Simulation is plan execution. Analysis
must not implement a separate funding engine.

An open-year result exposes actual income/expenses, projected remaining income/expenses, expected
full-year net result, variance from the original plan, and any explicit reserve adjustment.

## Exclusions

Retirement deliberately excludes:

- individual bond ladder and maturity simulation;
- individual Equity holdings and tax lots;
- rental-contract mechanics;
- choosing which physical property to sell;
- duplicated source-domain valuation formulas;
- direct dependencies on source-domain persistence entities.

The source domains may use those details to derive the reviewed starting state. Once frozen, Future
Retirement operates only on the aggregate planning economics required by the four buckets and cash
flows.

Adding a new Investment instrument or Long-Term asset type should require a Retirement change only
when it introduces genuinely new economic semantics that cannot be normalized into the existing
bucket/flow contracts.

## Economic starting buckets

Retirement distinguishes source composition from planning ownership:

```text
brokerage/free cash + designated cash reserve -> Cash
bond/fixed-income capital                    -> Bonds
ETF/stock/fund investment capital            -> Equities
property capital                             -> Real Estate
```

The reviewed baseline also carries the planning assumptions needed to project those balances, such as
Bond yield, Equity return, rental income/growth, safe-reserve years, harvest threshold/share, and
whether Equity principal may be used for spending.

Current/live source changes affect CURRENT immediately. Future changes only after an explicit
review/rebaseline updates the saved plan baseline.

## Recommended direction: policy-driven retirement simulation

The Investment Policy Statement should become a named, explainable funding policy applied by the
canonical yearly simulation. Keep Simulation deterministic: each year receives an explicit starting
portfolio state, spending need, realized or scenario return, inflation observation, allocation target,
and policy state. It returns both bucket balances and a decision trace. Analysis may evaluate
alternative return paths, but must call this same yearly engine rather than implement another funding
order.

The policy should default to the following behavior:

1. Add reliable recurring income to available spending cash. Measure planned spending after that
   income when calculating the bond reserve need. Keep irregular income and investment returns out of
   reliable recurring income.
2. Maintain a bond reserve target of 15 years of net planned spending. Show both the target amount
   and actual coverage in years. Use Bonds for spending when the ETF withdrawal gate is closed; when
   Bonds cannot cover the gap, continue through the configured emergency funding order and report the
   reserve breach and any unfunded amount.
3. Permit an Equity withdrawal for spending only when all three gates pass: the defined annual ETF
   return exceeds 7%, the flow-adjusted portfolio is above its prior high-water mark, and Equity
   allocation is above its target. Record each gate result and the amount withdrawn. Do not count
   internal rebalancing transfers as spending withdrawals.
4. Rebalance only when allocation is outside the target band. The default band is target allocation
   plus or minus 5 percentage points. Model rebalancing as a transfer between Bonds and Equities,
   separate from cash-flow funding.
5. Grow spending by the rolling three-year average of observed inflation. When the portfolio is more
   than 15% below its prior high-water mark, omit that year's inflation increase and expose the freeze
   in the decision trace. A single annual inflation observation must not replace the rolling average.
6. Treat a 20% or greater Equity decline from its prior high-water mark as a crash state: suspend
   Equity spending withdrawals and use Bonds. Keep the suspension active until the chosen recovery
   condition is reached; define that condition as part of policy configuration rather than assuming it.

The yearly decision trace should contain the inputs that explain its actions: flow-adjusted portfolio
peak and drawdown, annual Equity return, current and target allocation, reserve target and coverage,
inflation average, crash state, spending-withdrawal gates, rebalance decision, funding sources, and
ending bucket values. This makes timeline review auditable and lets the UI explain why spending came
from Bonds or Equities.

### Separate policy inputs from investment facts

The policy owns target allocation, rebalancing band, reserve years, spending rules, return gate,
crash threshold, and recovery rule. Investment and Long-Term continue to own observed balances,
returns, bond cash flows, maturities, taxes, and factual inflation/yield inputs where available. Save
policy inputs with the plan baseline. Do not have the engine query mutable source services during a
projection.

Add IKE contributions as explicit annual planning events with a contribution limit supplied for the
relevant year. Track the contribution separately from spending and investment return. Funding source
(realized gains or bond cash) should be recorded as an internal transfer/contribution decision; do not
assume an annual limit or tax treatment that is not in the reviewed inputs.

Bond-yield bands and active-portfolio-versus-benchmark review should initially produce annual review
indicators, not automatic allocation or sale actions. Their thresholds need a specified source,
measurement period, and treatment of taxes and fees before they can safely alter the projected path.

### Implementation sequence

1. Specify units and edge cases for return, high-water mark, drawdown, allocation, crash recovery,
   reserve basis, and inflation history. In particular, use a flow-adjusted high-water mark so
   contributions and withdrawals do not look like market performance.
2. Extend the immutable yearly input/result contracts with explicit policy state and decision trace;
   keep the current deterministic engine as the only owner of yearly bucket transitions.
3. Implement and validate bond-first spending, the three-part ETF gate, the 15-year reserve, and
   allocation-band rebalancing with controlled annual examples.
4. Add rolling inflation and drawdown spending freeze, then crash suspension and its recovery
   condition. Ensure state carries forward year to year and resets only under a documented rule.
5. Add IKE contribution events and annual yield/benchmark review indicators after their year-specific
   factual inputs and display semantics are settled.
6. Add historical stress paths or Monte Carlo as Analysis inputs to the same deterministic engine.
   Keep the base projection explainable and show sequence risk as a range of outcomes, not as a
   replacement for the saved plan.

### Decisions required before implementation

- Whether the 7% return gate is nominal or real, before or after tax, and calendar-year or trailing
  return.
- Whether the high-water mark and crash drawdown are measured on total portfolio value or Equities,
  nominal or inflation-adjusted, with external flows removed.
- Whether “above target” means above target weight or above the upper rebalance band.
- Whether the 15-year reserve covers gross spending or net spending after reliable income. The
  recommendation above uses net spending.
- Whether crash suspension ends at a new high-water mark or at a defined drawdown recovery threshold.
- How to fund required spending when the bond reserve is depleted and the ETF gate remains closed.
- The IKE annual limit and eligible funding/tax treatment for each calendar year.
- The factual source and observation period for inflation and bond yields, and the benchmark series,
  fees, and tax basis used for active-investment review.
