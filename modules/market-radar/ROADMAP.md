# Market Radar Roadmap

This roadmap is evidence-driven. A later stage should not be implemented merely because the data is
available; it should address a limitation observed in the previous stage.

## Guiding principle

Market Radar is a research-attention system, not an automated adviser.

The progression should remain:

```text
market activity
    -> persisted signals
    -> measured outcomes
    -> fundamentals
    -> analyst/media intelligence
    -> cross-signal research briefs
    -> optional extraction from Investory
```

Each stage should preserve explainability and avoid replacing observable evidence with a magic score.

---

## Stage 1 — Deterministic market activity

**Status: implemented / collecting evidence**

Goal: identify instruments whose market behaviour deserves investigation.

Capabilities:

- daily OHLCV ingestion;
- 20d / 60d momentum;
- relative volume;
- SMA50 distance;
- RSI14;
- states: NORMAL, EMERGING, TRENDING, HOT, EXTENDED, COOLING;
- persisted daily snapshots;
- configurable curated universe;
- batch/rate-safe nightly scanning;
- per-symbol failure isolation;
- read-only Radar UI.

Success criterion:

- scheduled scans run reliably across the configured universe;
- the UI consistently reduces the universe to a manageable number of interesting observations.

Do not tune thresholds aggressively during this stage. First collect comparable history.

---

## Stage 1.5 — Validation and signal quality

**Status: baseline implemented / collection integrity and execution-aware validation pending**

Goal: determine whether Radar states contain useful forward information.

Existing capabilities:

- persisted daily signal snapshots (immutability is intended but not yet enforced on conflict);
- 7/30/90-day forward outcomes;
- benchmark-relative returns;
- aggregate statistics by state and horizon;
- drill-down into observations.

Metrics to monitor:

- sample size;
- average and median return;
- average and median excess return;
- positive-return rate;
- benchmark-outperformance rate;
- dispersion/outliers.

Next improvements once enough data exists:

- median return and median excess return;
- max adverse/favourable excursion;
- confidence/sample-size indication;
- separation by market regime or sector if sample size permits.

Exit criterion:

- enough observations exist to judge whether at least some states outperform a simple baseline.
- if no state adds useful information, revise or simplify Stage 1 before adding more data sources.

### Fixed pilot collection scope

This is the recommended next implementation scope, recorded on 2026-10-30. These requirements
are not a claim that the collector or evaluator already implements them.

The pilot answers two separate questions:

1. Do `TRENDING` observations produce a useful research shortlist? Report `EMERGING` and `HOT`
   separately, without pooling them to improve a result.
2. Does `EXTENDED` identify conditions with worse subsequent returns or larger adverse excursions
   than comparable instruments? This is a caution hypothesis, not a short-selling strategy.

#### Collection contract

| Area | Fixed scope |
| --- | --- |
| Universe | Freeze the current bundled universe at pilot start; persist its symbol list and version. Retain all states, including `NORMAL`, for comparison. Record additions/removals as a new cohort. |
| Cadence | One completed daily observation per symbol/session. Retain the weekday 22:30 Europe/Warsaw schedule, but verify the expected completed session for each listing and reject unfinished bars. Market holidays are not failed scans. |
| Detection evidence | Store symbol, exchange/session date, capture timestamp in UTC, provider, rule/build version, universe version, state, reasons and all five input metrics. Retain the exact dated OHLCV input window or an immutable retrievable reference plus checksum. |
| Price semantics | Record currency, exchange timezone, adjustment basis and corporate-action handling. Use consistent price series for symbol and benchmark; label price returns explicitly. Unsupported dividend/split treatment must remain a visible limitation. |
| History | Preserve the first accepted signal. Identical reruns are no-ops; conflicting reruns are logged separately and cannot overwrite detection evidence. Provider corrections become separate revisions. |
| Completeness | Persist expected, accepted, missing, stale and failed symbols per session, with reasons and retry history. Retry missing data without rewriting accepted observations. |
| Themes | Continue the existing theme snapshots as secondary context. Freeze theme membership/version and retain available/expected member counts; theme effectiveness is a separate study. |
| Boundaries | Keep media, strategist targets, fundamentals and portfolio-dependent ranking outside this pilot. No additional sources are required to answer its two questions. |

The live snapshot adapter currently uses `ON CONFLICT ... DO UPDATE`, contrary to the README's
frozen-observation contract. Fix this before starting the clean prospective cohort. Preserve existing
rows as legacy evidence with unknown revision history; do not relabel them as immutable history.
Detection metadata and retained input evidence also require implementation.

#### Outcome contract

- Keep the existing 7/30/90 **calendar-day** signal-close outcomes as descriptive diagnostics.
  Record expected and actual target sessions and missing-data reasons. Do not skip a missing expected
  session by selecting an arbitrary later available bar; reconcile provider gaps separately.
- Add a separately versioned executable-proxy study: entry at the first regular-session open
  strictly after capture, exit at the close of the first scheduled trading session on/after
  entry-session date plus 7/30/90 calendar days. Require completed, exact dated bars. This is a
  hypothetical execution assumption, not evidence of an actual fill.
- Measure SPY over the same entry and exit timestamps/sessions where comparable. Flag incompatible
  exchange sessions rather than silently aligning different dates. Keep missing benchmarks visible.
- For that study retain entry/exit prices, dates, return, benchmark excess, worst adverse excursion
  and best favourable excursion from intervening daily lows/highs. Exclude incomplete paths from
  excursion statistics and report their count. Validate open/high/low inputs, not only close.
- Report gross price returns and explicit assumed round-trip cost sensitivity at 0/10/25/50 basis
  points. These are scenarios, not measured broker costs. Dividend effects and unmodelled execution
  risks remain visible; do not label this as a total-return trading backtest.
- Report all daily observations for state diagnostics. For the primary independent-entry proxy,
  use the first entry into each state per symbol, suppress overlapping entries for that horizon,
  and require a later exit/re-entry into the state before another eligible observation. Report
  repeated/overlapping observations separately, not as independent trades.

#### Recovery and measurement

1. Inventory matured but unevaluated legacy observations and retry their outcomes with counts and
   reason codes. Keep late-captured signals separate from prospective signals.
2. Reconcile Neon/k3s history by symbol/date and retain source provenance. Conflicts need explicit
   resolution; importing old data cannot create prospectively observed signals. No automatic database
   merge is part of collection enablement.
3. Freeze rules, universe and evaluation policy before the first clean cohort. Any change starts a
   new version; do not optimize thresholds on these pilot results.
4. Collect at least **60 completed market sessions**, then let the final cohort's **90-calendar-day**
   outcomes mature. Review collection health weekly and descriptive 7/30-day results monthly.
   This duration is an operational minimum, not proof of sufficient statistical power.
5. Target at least **98% accepted symbol/session coverage** and **98% scored eligible outcomes**
   after retries; publish both denominators, exclusions and unresolved gaps. A shortfall blocks a
   final verdict rather than being hidden by filtering.
6. Report each state/horizon with observation count, unique symbols, distinct signal dates, mean,
   median, excess return, win rate, tail losses and excursions. Compare against SPY and same-date
   `NORMAL`; add sector/volatility-matched comparisons only where point-in-time metadata exists.
   Show sensitivity to removing the strongest symbol/date and to cost assumptions. Use inference
   that accounts for dependence across symbols and dates; raw observation count is not sample size.
7. A state with fewer than **30 distinct eligible symbols and 20 distinct signal dates** remains
   inconclusive under the pilot's reporting floor. Even above that floor, require a consistent
   effect across cohorts and uncertainty estimates before claiming evidence of usefulness.

#### Practical output and completion

Produce a dated daily research view with fresh `TRENDING` candidates, separate `EMERGING`/`HOT`
sections, `EXTENDED` cautions, state transitions, reasons and input metrics. Display capture/session
dates and stale/missing status. Missing scans cannot turn an old observation into a current idea.
An all-universe caution list is sufficient; identifying held instruments belongs to the later
portfolio-context stage. Telegram delivery is a separate feature, not a collection prerequisite.

The pilot ends with one of three explicit conclusions per hypothesis: **supported**, **not supported**,
or **inconclusive**. Support requires reliable collection and useful results under the declared
comparisons and execution/cost assumptions; a positive average alone is insufficient. Extend collection
when evidence is sparse. Broader sources and threshold tuning remain deferred until this review.

---

## Stage 2 — Fundamental confirmation

**Status: planned**

Goal: distinguish market activity supported by business improvement from price/attention alone.

Candidate sources:

- SEC EDGAR/XBRL for US issuers;
- a replaceable fundamentals provider for non-US listings;
- analyst-estimate/revision source only if licensing and API stability are acceptable.

Candidate signals:

- revenue/EPS growth;
- margin trend;
- free cash flow;
- leverage;
- capex/R&D trend;
- valuation percentile versus own history;
- earnings/revenue estimate revisions.

Expected output:

```text
TRENDING
market confirmation: strong
fundamental confirmation: improving
valuation: normal/high
```

Success criterion:

- fundamental confirmation materially improves validation statistics or reduces false positives.

---

## Stage 3 — Themes and breadth

**Status: implemented / collecting evidence**

Goal: identify trends larger than a single ticker.

Capabilities:

- curated sector/theme definitions;
- proxy ETF 20-day relative strength versus SPY;
- breadth inside a theme;
- percentage of available members above SMA50;
- percentage outperforming the benchmark;
- persisted theme snapshots;
- states: ACCELERATING, STRONG, NEUTRAL, WEAKENING;
- read-only themes UI.

Deferred until the first breadth history exists:

- SMA200 breadth;
- volume participation at theme level;
- theme-specific forward validation.

Example output:

```text
SEMICONDUCTORS
state: accelerating
breadth: 72%
relative strength: improving
volume participation: elevated
```

Success criterion:

- theme information explains or prioritizes individual ticker signals better than ticker-only data.

---

## Stage 4 — Analyst / media radar

**Status: initial implementation / collecting media evidence**

Goal: track changes in external investment theses without treating popularity as a buy signal.

Implemented now:

- replaceable `MediaSourcePort`;
- Yahoo Finance RSS adapter for public ticker headlines;
- durable, de-duplicated media observations;
- per-ticker 7-day mention count versus previous 7 days;
- independent-source count;
- explicit bullish/neutral/bearish counts only when a structured source supplies stance;
- admin-only analyst observation ingestion endpoint;
- media attention UI with per-ticker mention drill-down.

Deferred sources/capabilities:

- selected YouTube transcripts/subtitles;
- podcasts/transcripts;
- newsletters/articles where legally and technically accessible;
- structured analyst consensus provider;
- conviction, horizon, thesis, risks, and opinion-change extraction.

Important rules:

- count independent theses, not repeated copies of the same narrative;
- opinion changes are more informative than repeated unchanged recommendations;
- media consensus is a research-candidate signal, never a direct BUY signal.

Success criterion:

- media/analyst changes add measurable value beyond deterministic/fundamental signals.

---

## Stage 5 — AI research synthesis

**Status: future**

Goal: explain correlations between deterministic evidence rather than inventing the evidence.

Possible output:

```text
Why this surfaced:
- relative volume increased to 2.1x;
- 20d relative strength improved;
- earnings estimates moved higher;
- three independent tracked sources turned bullish.

Risk:
- valuation is near the upper end of its historical range.
```

LLM responsibilities:

- summarize;
- compare theses;
- identify agreement/disagreement;
- produce research briefs;
- answer natural-language questions over stored Radar evidence.

LLM non-responsibilities:

- fabricate market facts;
- overwrite deterministic calculations;
- place trades;
- convert weak evidence into a definitive recommendation.

---

## Stage 6 — Investory portfolio relevance

**Status: planned after Radar evidence is useful**

Goal: connect market intelligence with personal exposure without coupling Radar to Investory's
accounting implementation.

Candidate context:

- owned / watchlist / new;
- direct position weight;
- indirect ETF/theme exposure;
- concentration overlap.

Intended boundary:

```text
Market Radar -> PortfolioContextPort -> Investory adapter/API
```

If Radar is extracted later, this becomes an HTTP/plugin boundary without changing Radar's domain.

---

## Stage 7 — Standalone extraction decision

**Status: decision point, not guaranteed**

Extract Market Radar from Investory only if the experiment proves useful and one or more of these
becomes true:

- scan/data workloads materially differ from Investory;
- independent deployment/scheduling is useful;
- additional users/portfolios should consume Radar;
- provider credentials or scaling deserve isolation;
- Radar development cadence starts affecting Investory stability.

Before extraction, ensure:

- Radar depends only on its own domain/API/ports;
- provider adapters can move without Investment internals;
- Investory integration is represented through explicit contracts;
- schema ownership is clear.

The target should be extraction, not rewrite.

---

## Explicitly out of scope

Unless the project direction changes, Radar should not become:

- an autonomous trading bot;
- high-frequency/intraday execution infrastructure;
- a substitute for licensed real-time market data;
- a social-media popularity leaderboard;
- a guaranteed stock-selection engine.

The value proposition is simpler: reduce market noise, surface explainable changes, and measure
whether those changes actually deserve attention.
