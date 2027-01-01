package com.smartbox.investory.investment.reporting.dashboard.application;

import com.smartbox.investory.investment.api.reporting.DashboardPeriod;
import com.smartbox.investory.investment.api.reporting.InvestmentDashboardApi.DashboardPageView;
import com.smartbox.investory.investment.api.reporting.InvestmentDashboardApi.DashboardQuery;
import com.smartbox.investory.investment.api.reporting.model.AccountBalance;
import com.smartbox.investory.investment.api.reporting.model.AssetAllocationView;
import com.smartbox.investory.investment.api.reporting.model.Benchmark;
import com.smartbox.investory.investment.api.reporting.model.BenchmarkView;
import com.smartbox.investory.investment.api.reporting.model.CashFlowView;
import com.smartbox.investory.investment.api.reporting.model.DashboardNavigationView;
import com.smartbox.investory.investment.api.reporting.model.DataQualityView;
import com.smartbox.investory.investment.api.reporting.model.InstrumentPerformance;
import com.smartbox.investory.investment.api.reporting.model.MonthlyPerformanceView;
import com.smartbox.investory.investment.api.reporting.model.OverviewView;
import com.smartbox.investory.investment.api.reporting.model.PerformanceSummary;
import com.smartbox.investory.investment.api.reporting.model.PerformanceView;
import com.smartbox.investory.investment.api.reporting.model.PortfolioStructureView;
import com.smartbox.investory.investment.api.reporting.model.PositionsView;
import com.smartbox.investory.investment.api.reporting.model.ReturnMetric;
import com.smartbox.investory.investment.api.reporting.model.RiskView;
import com.smartbox.investory.investment.performance.PortfolioMetricsService;
import com.smartbox.investory.investment.performance.model.Performance;
import com.smartbox.investory.investment.performance.model.Portfolio;
import com.smartbox.investory.investment.performance.model.PortfolioDataQuality;
import com.smartbox.investory.investment.performance.model.RiskExposureSummary;
import com.smartbox.investory.investment.reporting.BenchmarkService;
import com.smartbox.investory.investment.reporting.PerformanceResult;
import com.smartbox.investory.investment.reporting.PortfolioPerformanceQuery;
import com.smartbox.investory.investment.reporting.ReturnEstimateCalculator;
import com.smartbox.investory.investment.reporting.dashboard.service.DashboardOperationalContextService;
import com.smartbox.investory.investment.reporting.dashboard.service.DashboardPeriodViewService;
import com.smartbox.investory.investment.reporting.dashboard.service.PortfolioStructureQuery;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class InvestmentDashboardFacade {
  private static final int ATTRIBUTION_NAMED_LIMIT = 14;

  private final PortfolioMetricsService portfolioMetricsService;
  private final BenchmarkService benchmarkService;
  private final DashboardPeriodViewService periodViewService;
  private final PortfolioPeriodMetricsService periodMetricsService;
  private final String performanceKpiStart;
  private final PortfolioPerformanceQuery performanceQuery;
  private final DashboardOperationalContextService operationalContextService;
  private final PortfolioStructureQuery portfolioStructureQuery;
  private final BigDecimal benchmarkExpectedReturn;

  @org.springframework.beans.factory.annotation.Autowired
  public InvestmentDashboardFacade(
      PortfolioMetricsService portfolioMetricsService,
      BenchmarkService benchmarkService,
      DashboardPeriodViewService periodViewService,
      PortfolioPeriodMetricsService periodMetricsService,
      @Value("${app.portfolio.performance-kpi-start}") String performanceKpiStart,
      PortfolioPerformanceQuery performanceQuery,
      DashboardOperationalContextService operationalContextService,
      PortfolioStructureQuery portfolioStructureQuery,
      @Value("${app.portfolio.expected-return.benchmark:0.07}")
          BigDecimal benchmarkExpectedReturn) {
    this.portfolioMetricsService = portfolioMetricsService;
    this.benchmarkService = benchmarkService;
    this.periodViewService = periodViewService;
    this.periodMetricsService = periodMetricsService;
    this.performanceKpiStart = yearMonth(performanceKpiStart);
    this.performanceQuery = Objects.requireNonNull(performanceQuery, "performanceQuery");
    this.operationalContextService = operationalContextService;
    this.portfolioStructureQuery = portfolioStructureQuery;
    this.benchmarkExpectedReturn = benchmarkExpectedReturn;
  }

  public DashboardPageView loadDashboard(DashboardQuery query) {
    DashboardPeriod selectedPeriod = query.period();
    PerformanceResults performanceResults = new PerformanceResults(query.portfolioId());
    Portfolio calculatedPortfolio =
        query.freshFacts()
            ? portfolioMetricsService.calculateFreshTotalProfitLoss(query.portfolioId())
            : portfolioMetricsService.calculateTotalProfitLoss(query.portfolioId());
    PerformanceResult historicalPerformance =
        calculatedPortfolio.isValuationComplete()
            ? canonicalKpiPerformance(
                calculatedPortfolio.getMonthlyPerformance(), performanceResults)
            : null;
    Portfolio portfolio = periodViewService.filter(calculatedPortfolio, selectedPeriod);

    List<Long> benchmarkAccounts = query.hasExplicitAccountSelection() ? query.accountIds() : null;
    Benchmark benchmarkInput =
        query.freshFacts()
            ? benchmarkService.calculateFresh(query.portfolioId(), benchmarkAccounts)
            : benchmarkService.calculate(query.portfolioId(), benchmarkAccounts);
    Benchmark benchmark = periodViewService.filter(benchmarkInput, selectedPeriod);
    Map<Long, AccountPeriodMetrics> accountPeriodMetrics =
        portfolio.isValuationComplete()
            ? accountPeriodMetrics(portfolio.getMonthlyPerformance())
            : Map.of();
    portfolio.setAccountBalances(
        periodAccountBalances(
            portfolio.getAccountBalances(),
            benchmark,
            accountPeriodMetrics,
            portfolio.isValuationComplete()));
    portfolio.setAccountBalancesTotal(
        periodAccountBalancesTotal(
            portfolio.getAccountBalances(),
            portfolio.getAccountBalancesTotal(),
            benchmark,
            accountPeriodMetrics,
            portfolio.isValuationComplete()));

    PerformanceResult canonical =
        canonicalPerformance(portfolio.getMonthlyPerformance(), performanceResults, selectedPeriod);
    PerformanceResult totalReturnPerformance = canonical;
    PeriodPerformance periodPerformance = periodPerformance(canonical);
    OverviewView overview =
        overview(portfolio, benchmark, periodPerformance, selectedPeriod, query.portfolioId());
    return new DashboardPageView(
        overview,
        new PerformanceView(
            benchmark(benchmark),
            performanceSummary(
                performanceResults,
                benchmark,
                benchmarkInput,
                portfolio.getMonthlyPerformance(),
                canonical,
                historicalPerformance,
                totalReturnPerformance,
                portfolio.isValuationComplete()),
            portfolio.isValuationComplete() ? topGainers(portfolio) : List.of(),
            portfolio.isValuationComplete() ? topLosers(portfolio) : List.of(),
            performanceKpiStart),
        overview.positions(),
        overview.cashFlow(),
        overview.riskExposure(),
        overview.dataQuality(),
        selectedPeriod,
        List.of(DashboardPeriod.values()),
        navigation(query, benchmark));
  }

  public PerformanceKpi loadPerformanceKpi(Long portfolioId) {
    PerformanceResults performanceResults = new PerformanceResults(portfolioId);
    Portfolio portfolio = portfolioMetricsService.calculateTotalProfitLoss(portfolioId);
    Benchmark benchmark = benchmarkService.calculate(portfolioId, null);
    if (!portfolio.isValuationComplete()) {
      return performanceKpi(performanceResults, benchmark, null, null);
    }
    return performanceKpi(
        performanceResults,
        benchmark,
        canonicalKpiPerformance(portfolio.getMonthlyPerformance(), performanceResults),
        canonicalCurrentPeriodPerformance(portfolio.getMonthlyPerformance(), performanceResults));
  }

  public record PerformanceKpi(
      ReturnMetric totalReturn,
      String startDate,
      ReturnMetric historicalAnnualizedReturn,
      BigDecimal expectedAnnualReturn,
      BigDecimal historyYears,
      String historyContext) {}

  private static String yearMonth(String value) {
    if (value == null || value.isBlank()) {
      return "2026-01";
    }
    return value.length() >= 7 ? value.substring(0, 7) : value;
  }

  private DashboardNavigationView navigation(DashboardQuery query, Benchmark benchmark) {
    if (!query.hasExplicitAccountSelection()) {
      return new DashboardNavigationView(query.portfolioId(), List.of());
    }
    List<Benchmark.AccountOption> options = benchmark.getAccountOptions();
    if (options == null || options.isEmpty()) {
      return new DashboardNavigationView(query.portfolioId(), query.accountIds());
    }
    List<Long> eligibleIds = options.stream().map(Benchmark.AccountOption::id).toList();
    List<Long> selectedIds =
        options.stream()
            .filter(Benchmark.AccountOption::selected)
            .map(Benchmark.AccountOption::id)
            .toList();
    return new DashboardNavigationView(
        query.portfolioId(),
        new java.util.HashSet<>(eligibleIds).equals(new java.util.HashSet<>(selectedIds))
            ? List.of()
            : selectedIds);
  }

  private PerformanceSummary performanceSummary(
      PerformanceResults performanceResults,
      Benchmark benchmark,
      Benchmark benchmarkHistory,
      Performance performance,
      PerformanceResult canonical,
      PerformanceResult historicalPerformance,
      PerformanceResult totalReturnPerformance,
      boolean valuationComplete) {
    if (!valuationComplete) {
      ReturnMetric unavailable =
          ReturnMetric.unavailable(
              ReturnMetric.Status.INSUFFICIENT_DATA,
              "Authoritative portfolio valuation is incomplete");
      return new PerformanceSummary(
          null,
          benchmark.getBenchmarkReturnPct(),
          null,
          null,
          null,
          null,
          "—",
          null,
          "—",
          null,
          unavailable,
          unavailable,
          null,
          unavailable,
          unavailable,
          null,
          ReturnMetric.available(benchmarkExpectedReturn),
          "Benchmark estimate; portfolio valuation unavailable");
    }
    String best = "—", worst = "—";
    double bestValue = 0, worstValue = 0;
    if (performance != null
        && performance.getCalculateMonthlyPerformance() != null
        && !performance.getCalculateMonthlyPerformance().isEmpty()) {
      var bestEntry =
          performance.getCalculateMonthlyPerformance().entrySet().stream()
              .max(java.util.Map.Entry.comparingByValue())
              .orElseThrow();
      var worstEntry =
          performance.getCalculateMonthlyPerformance().entrySet().stream()
              .min(java.util.Map.Entry.comparingByValue())
              .orElseThrow();
      best = bestEntry.getKey();
      bestValue = bestEntry.getValue();
      worst = worstEntry.getKey();
      worstValue = worstEntry.getValue();
    }
    PerformanceKpi performanceKpi =
        performanceKpi(
            performanceResults, benchmarkHistory, historicalPerformance, totalReturnPerformance);
    ReturnMetric selectedPeriodReturn = metric(canonical, true);
    return new PerformanceSummary(
        selectedPeriodReturn.status() == ReturnMetric.Status.AVAILABLE
            ? selectedPeriodReturn.value().movePointRight(2).doubleValue()
            : benchmark.getPortfolioReturnPct(),
        benchmark.getBenchmarkReturnPct(),
        benchmark.getAlpha(),
        canonical == null ? benchmark.getPortfolioPl() : canonical.investmentResult().doubleValue(),
        currentDrawdown(benchmark),
        maximumDrawdown(benchmark),
        best,
        bestValue,
        worst,
        worstValue,
        metric(canonical, true),
        metric(canonical, false),
        canonical == null ? null : canonical.attribution(),
        performanceKpi.totalReturn(),
        performanceKpi.historicalAnnualizedReturn(),
        performanceKpi.startDate(),
        ReturnMetric.available(performanceKpi.expectedAnnualReturn()),
        performanceKpi.historyContext());
  }

  private PerformanceKpi performanceKpi(
      PerformanceResults performanceResults,
      Benchmark benchmark,
      PerformanceResult historicalPerformance,
      PerformanceResult totalReturnPerformance) {
    ReturnMetric totalReturn = metric(totalReturnPerformance, true);
    if (historicalPerformance == null || historicalPerformance.period() == null) {
      return new PerformanceKpi(
          totalReturn,
          null,
          ReturnMetric.unavailable(ReturnMetric.Status.INSUFFICIENT_DATA, "No portfolio history"),
          benchmarkExpectedReturn,
          BigDecimal.ZERO,
          "Benchmark estimate");
    }
    LocalDate end = historicalPerformance.period().endDate();
    int lastCompletedYear =
        end.getDayOfYear() == end.lengthOfYear() ? end.getYear() : end.getYear() - 1;
    Map<Integer, BigDecimal> benchmarkReturns =
        new LinkedHashMap<>(ReturnEstimateCalculator.SPY_ANNUAL_RETURNS);
    // Prefer persisted completed-year prices when available; these exclude distributions.
    // Fixed SPY total-return references remain the fallback for missing years.
    benchmarkReturns.putAll(benchmarkService.completedAnnualPriceReturns(lastCompletedYear + 1));
    Map<Integer, BigDecimal> annualReturns = new LinkedHashMap<>(benchmarkReturns);
    annualReturns.putAll(
        annualPortfolioReturns(
            performanceResults,
            lastCompletedYear + 1,
            YearMonth.parse(performanceKpiStart).atDay(1)));
    ReturnMetric forecast =
        ReturnEstimateCalculator.geometricForecast(
            lastCompletedYear, annualReturns, benchmarkExpectedReturn);
    return new PerformanceKpi(
        totalReturn,
        totalReturnPerformance == null || totalReturnPerformance.period() == null
            ? null
            : totalReturnPerformance.period().startDate().toString(),
        ReturnMetric.unavailable(
            ReturnMetric.Status.INSUFFICIENT_DATA,
            "Historical annualized TWR is not a profile KPI"),
        forecast.value(),
        BigDecimal.valueOf(
                historicalPerformance
                    .period()
                    .startDate()
                    .until(
                        historicalPerformance.period().endDate(),
                        java.time.temporal.ChronoUnit.MONTHS))
            .add(BigDecimal.ONE)
            .divide(BigDecimal.valueOf(12), 8, java.math.RoundingMode.HALF_UP),
        "50% five-year geometric return + 50% long-term baseline; completed years use portfolio "
            + "TWR, then SPY price returns (excluding dividends), then fixed SPY references");
  }

  private Map<Integer, BigDecimal> annualPortfolioReturns(
      PerformanceResults performanceResults, int currentYear, LocalDate periodStart) {
    if (performanceResults.portfolioId == null || periodStart == null) return Map.of();
    Map<Integer, BigDecimal> result = new LinkedHashMap<>();
    for (int year = currentYear - 5; year < currentYear; year++) {
      // Portfolio history before the configured KPI start is outside the observed scope.
      // Those slots intentionally use the fixed SPY fallback in the caller.
      if (LocalDate.of(year, 1, 1).isBefore(periodStart)) continue;
      PerformanceResult annual =
          performanceResults.forMonths(YearMonth.of(year, 1), YearMonth.of(year, 12));
      ReturnMetric value = metric(annual, true);
      if (value.status() == ReturnMetric.Status.AVAILABLE) result.put(year, value.value());
    }
    return result;
  }

  private static Map<Integer, BigDecimal> spyAnnualReturns(Benchmark benchmark) {
    if (benchmark == null || benchmark.getLabels() == null) return Map.of();
    Map<String, Double> cumulative = new LinkedHashMap<>();
    for (int i = 0; i < benchmark.getLabels().size(); i++) {
      Double value =
          benchmark.getBenchmarkReturnCurve() != null
                  && i < benchmark.getBenchmarkReturnCurve().size()
              ? benchmark.getBenchmarkReturnCurve().get(i)
              : null;
      if (value != null) cumulative.put(benchmark.getLabels().get(i), value / 100.0);
    }
    Map<Integer, BigDecimal> result = new LinkedHashMap<>();
    cumulative.keySet().stream()
        .map(YearMonth::parse)
        .map(YearMonth::getYear)
        .distinct()
        .forEach(
            year -> {
              Double previous = cumulative.get(YearMonth.of(year - 1, 12).toString());
              Double closing = cumulative.get(YearMonth.of(year, 12).toString());
              if (previous != null && closing != null && previous > -1.0) {
                result.put(year, BigDecimal.valueOf((1.0 + closing) / (1.0 + previous) - 1.0));
              }
            });
    return result;
  }

  private PeriodPerformance periodPerformance(PerformanceResult canonical) {
    Objects.requireNonNull(canonical, "canonical performance result");
    double deposits = canonical.contributions().doubleValue();
    double withdrawals = canonical.withdrawals().doubleValue();
    double netExternalFlow = canonical.netExternalFlows().doubleValue();
    double realizedProfit = canonical.realizedProfit().doubleValue();
    double dividends = canonical.dividends().doubleValue();
    double taxes = canonical.taxes().doubleValue();
    double interest = canonical.interest().doubleValue();
    double equityTotal = 0.0;
    int equityObservations = 0;
    if (canonical != null && canonical.startValue() != null && canonical.endValue() != null) {
      double averageEquity =
          (canonical.startValue().doubleValue() + canonical.endValue().doubleValue()) / 2.0;
      if (averageEquity > 0.0) {
        equityTotal = averageEquity;
        equityObservations = 1;
      }
    }
    ReturnMetric selectedPeriodReturn = metric(canonical, true);
    double profit = canonical.investmentResult().doubleValue();
    Double returnPct = null;
    if (selectedPeriodReturn.status() == ReturnMetric.Status.AVAILABLE) {
      returnPct = selectedPeriodReturn.value().movePointRight(2).doubleValue();
    }
    return new PeriodPerformance(
        profit,
        returnPct,
        deposits,
        withdrawals,
        netExternalFlow,
        realizedProfit,
        dividends,
        periodMetricsService.signedTax(taxes),
        interest,
        equityObservations == 0 ? 0.0 : equityTotal / equityObservations);
  }

  private PerformanceResult canonicalPerformance(
      Performance performance, PerformanceResults performanceResults, DashboardPeriod period) {
    if (performance == null
        || performance.getCalculateMonthlyPerformance() == null
        || performance.getCalculateMonthlyPerformance().isEmpty()) {
      // Display history does not determine whether canonical reporting is available.
      // Reuse the same configured/selected lower bound as the period view filter.
      return performanceResults.forMonths(periodViewService.startMonth(period), null);
    }
    java.util.NavigableSet<java.time.YearMonth> months = new java.util.TreeSet<>();
    performance
        .getCalculateMonthlyPerformance()
        .keySet()
        .forEach(label -> months.add(java.time.YearMonth.parse(label)));
    return performanceResults.forMonths(months.getFirst(), months.getLast());
  }

  private PerformanceResult canonicalKpiPerformance(
      Performance performance, PerformanceResults performanceResults) {
    if (performance == null
        || performance.getCalculateMonthlyPerformance() == null
        || performance.getCalculateMonthlyPerformance().isEmpty()) {
      return null;
    }
    YearMonth last =
        performance.getCalculateMonthlyPerformance().keySet().stream()
            .map(YearMonth::parse)
            .max(YearMonth::compareTo)
            .orElse(null);
    YearMonth first = YearMonth.parse(performanceKpiStart);
    return first == null || last == null || first.isAfter(last)
        ? null
        : performanceResults.forMonths(first, last);
  }

  private PerformanceResult canonicalCurrentPeriodPerformance(
      Performance performance, PerformanceResults performanceResults) {
    if (performance == null
        || performance.getCalculateMonthlyPerformance() == null
        || performance.getCalculateMonthlyPerformance().isEmpty()) {
      return null;
    }
    YearMonth last =
        performance.getCalculateMonthlyPerformance().keySet().stream()
            .map(YearMonth::parse)
            .max(YearMonth::compareTo)
            .orElse(null);
    YearMonth configuredStart = YearMonth.parse(performanceKpiStart);
    if (last == null || configuredStart.isAfter(last)) return null;
    return performanceResults.forMonths(configuredStart, last);
  }

  /** Reuses canonical results only within this load; subsequent requests read fresh values. */
  private final class PerformanceResults {
    private final Long portfolioId;
    private final Map<MonthRange, PerformanceResult> results = new LinkedHashMap<>();

    private PerformanceResults(Long portfolioId) {
      this.portfolioId = portfolioId;
    }

    private PerformanceResult forMonths(YearMonth from, YearMonth to) {
      return results.computeIfAbsent(
          new MonthRange(from, to),
          range -> {
            PerformanceResult result =
                performanceQuery.forPortfolioMonths(portfolioId, range.from(), range.to());
            if (result == null) {
              throw new IllegalStateException("PortfolioPerformanceQuery returned no result");
            }
            return result;
          });
    }
  }

  private record MonthRange(YearMonth from, YearMonth to) {}

  private ReturnMetric metric(PerformanceResult result, boolean twr) {
    return result == null
        ? ReturnMetric.unavailable(ReturnMetric.Status.INSUFFICIENT_DATA, "No canonical result")
        : twr ? result.timeWeightedReturn() : result.moneyWeightedReturn();
  }

  private PortfolioStructureView portfolioStructure(
      Portfolio portfolio, AssetAllocationView allocation) {
    return portfolioStructureQuery.fromAllocation(portfolio, allocation);
  }

  private OverviewView overview(
      Portfolio portfolio,
      Benchmark benchmark,
      PeriodPerformance periodPerformance,
      DashboardPeriod selectedPeriod,
      Long portfolioId) {
    PortfolioStructureView structure = portfolioStructureQuery.load(portfolioId, portfolio);
    AssetAllocationView allocation = structure.assetAllocation();
    return new OverviewView(
        portfolio.isValuationComplete() ? BigDecimal.valueOf(portfolio.getBalance()) : null,
        portfolio.isValuationComplete() ? BigDecimal.valueOf(periodPerformance.profit()) : null,
        BigDecimal.valueOf(portfolio.getNetDeposits()),
        portfolio.isValuationComplete() ? decimal(periodPerformance.returnPct()) : null,
        BigDecimal.valueOf(periodPerformance.incomeTotal()),
        portfolio.isValuationComplete()
            ? BigDecimal.valueOf(incomeYield(periodPerformance, portfolio))
            : null,
        portfolio.isValuationComplete() ? BigDecimal.valueOf(periodPerformance.profit()) : null,
        decimal(crossRateToPln(portfolio, com.smartbox.investory.shared.currency.CurrencyType.EUR)),
        decimal(rate(portfolio, com.smartbox.investory.shared.currency.CurrencyType.PLN)),
        portfolio.getAccountBalances(),
        portfolio.getAccountBalancesTotal(),
        portfolio.getExchangeRates().entrySet().stream()
            .collect(
                java.util.stream.Collectors.toMap(
                    java.util.Map.Entry::getKey, entry -> BigDecimal.valueOf(entry.getValue()))),
        portfolio.getBaseCurrency(),
        cashFlow(portfolio, periodPerformance, selectedPeriod),
        positions(portfolio),
        risk(portfolio.getRiskExposure()),
        dataQuality(portfolio.getDataQuality()),
        portfolio.isValuationComplete()
            ? monthlyPerformance(portfolio.getMonthlyPerformance())
            : new MonthlyPerformanceView(
                null,
                portfolio.getMonthlyPerformance() == null
                    ? null
                    : portfolio.getMonthlyPerformance().getMonthlyOperationsCount(),
                portfolio.getMonthlyPerformance() == null
                    ? null
                    : portfolio.getMonthlyPerformance().getMonthlyCashflow(),
                null),
        operationalContextService == null
            ? null
            : operationalContextService.load(portfolioId, portfolio),
        allocation,
        structure);
  }

  private Double incomeYield(PeriodPerformance periodPerformance, Portfolio portfolio) {
    return periodMetricsService.incomeYield(
        periodPerformance.incomeTotal(),
        periodPerformance.averageEquity(),
        portfolio.getNetDeposits());
  }

  private double currentDrawdown(Benchmark benchmark) {
    List<Double> curve = benchmark.getPortfolioReturnCurve();
    if (curve == null || curve.isEmpty()) return 0.0;
    double peak = 1.0;
    double current = 0.0;
    for (Double value : curve) {
      if (value == null) continue;
      double equity = 1.0 + value / 100.0;
      peak = Math.max(peak, equity);
      current = equity / peak * 100.0 - 100.0;
    }
    return current;
  }

  private double maximumDrawdown(Benchmark benchmark) {
    List<Double> curve = benchmark.getPortfolioReturnCurve();
    if (curve == null || curve.isEmpty()) return 0.0;
    double peak = 1.0;
    double maximum = 0.0;
    for (Double value : curve) {
      if (value == null) continue;
      double equity = 1.0 + value / 100.0;
      peak = Math.max(peak, equity);
      maximum = Math.min(maximum, equity / peak * 100.0 - 100.0);
    }
    return maximum;
  }

  private Double rate(
      Portfolio portfolio, com.smartbox.investory.shared.currency.CurrencyType currency) {
    return portfolio.getExchangeRates() == null ? null : portfolio.getExchangeRates().get(currency);
  }

  private Double crossRateToPln(
      Portfolio portfolio, com.smartbox.investory.shared.currency.CurrencyType currency) {
    Double pln = rate(portfolio, com.smartbox.investory.shared.currency.CurrencyType.PLN);
    Double source = rate(portfolio, currency);
    return pln == null || source == null || source == 0.0 ? null : pln / source;
  }

  private CashFlowView cashFlow(
      Portfolio portfolio, PeriodPerformance periodPerformance, DashboardPeriod selectedPeriod) {
    return new CashFlowView(
        portfolio.getDeposits(),
        portfolio.getWithdrawals(),
        portfolio.getCash(),
        periodPerformance.realizedProfit(),
        periodPerformance.dividends(),
        periodPerformance.taxes(),
        periodPerformance.interest(),
        portfolio.getCapitalGainsTax(),
        portfolio.getLossCarryForward(),
        // Payer ranking is an all-time portfolio snapshot. Keep it available while the
        // surrounding income totals follow the selected dashboard period.
        portfolio.getDividendGainers(),
        portfolio.getAccountFunding());
  }

  private PositionsView positions(Portfolio portfolio) {
    return new PositionsView(
        portfolio.getUnrealizedProfit(),
        portfolio.getOpenPositionValues(),
        portfolio.getOpenPositionValuesTotal());
  }

  private RiskView risk(RiskExposureSummary risk) {
    RiskExposureSummary value = risk == null ? RiskExposureSummary.unavailable(0.0) : risk;
    return new RiskView(
        value.largestAssetWeightPct(),
        value.topFiveAssetConcentrationPct(),
        value.baseCurrencyAccountExposurePct(),
        value.foreignCurrencyAccountExposurePct(),
        value.availableCash(),
        value.incomeSinceInception(),
        concentrationWarning(value.topFiveAssetConcentrationPct()),
        value.periodLabel(),
        value.warnings());
  }

  private String concentrationWarning(Double topFivePct) {
    return topFivePct != null && topFivePct >= 60.0 ? "High" : null;
  }

  private DataQualityView dataQuality(PortfolioDataQuality quality) {
    PortfolioDataQuality value = quality == null ? PortfolioDataQuality.unknown() : quality;
    return new DataQualityView(
        value.state(),
        value.reconciledAccounts(),
        value.totalAccounts(),
        value.pricedOpenPositions(),
        value.totalOpenPositions(),
        value.missingPriceCount(),
        value.stalePriceCount(),
        value.proxyPriceCount(),
        value.estimatedPriceCount(),
        value.missingFxCount(),
        value.ambiguousCostBasisCurrencyCount(),
        value.unclassifiedCashOperationCount(),
        value.latestBrokerReconciliationAt(),
        value.latestImportAt(),
        value.latestPriceDate(),
        value.latestFxMonth(),
        value.latestReportingRefreshAt(),
        value.issues());
  }

  private MonthlyPerformanceView monthlyPerformance(Performance performance) {
    return performance == null
        ? new MonthlyPerformanceView(null, null, null, null)
        : new MonthlyPerformanceView(
            performance.getCalculateMonthlyPerformance(), performance.getMonthlyOperationsCount(),
            performance.getMonthlyCashflow(), performance.getMonthlyAttributions());
  }

  private BenchmarkView benchmark(Benchmark benchmark) {
    return new BenchmarkView(
        benchmark.isPortfolioPerformanceAvailable(),
        benchmark.isPortfolioPerformanceAvailable(),
        benchmark.isBenchmarkAvailable(),
        benchmark.getSymbol(),
        benchmark.getLabels(),
        benchmark.getPortfolioCurve(),
        benchmark.getBenchmarkCurve(),
        benchmark.getPortfolioReturnCurve(),
        benchmark.getBenchmarkReturnCurve(),
        benchmark.getInvestedCapital(),
        benchmark.getPortfolioPl(),
        benchmark.getBenchmarkPl(),
        benchmark.getPortfolioReturnPct(),
        benchmark.getBenchmarkReturnPct(),
        benchmark.getAlpha(),
        benchmark.getAccountOptions(),
        benchmark.getAccountSeries(),
        benchmark.isAccountValuesAvailable(),
        benchmark.getSelectedAccountValueYear(),
        benchmark.getAccountValueYears());
  }

  private List<InstrumentPerformance> topGainers(Portfolio portfolio) {
    return top(portfolio, true);
  }

  private List<AccountBalance> periodAccountBalances(
      List<AccountBalance> accounts,
      Benchmark benchmark,
      Map<Long, AccountPeriodMetrics> accountPeriodMetrics,
      boolean valuationComplete) {
    if (accounts == null) {
      return List.of();
    }
    if (!valuationComplete) {
      return accounts.stream().map(InvestmentDashboardFacade::withoutValuationReturns).toList();
    }
    Map<Long, Benchmark.AccountSeries> seriesByAccount =
        benchmark.getAccountSeries().stream()
            .collect(java.util.stream.Collectors.toMap(Benchmark.AccountSeries::id, s -> s));
    return accounts.stream()
        .map(
            account -> {
              Benchmark.AccountSeries series = seriesByAccount.get(account.getAccountId());
              AccountPeriodMetrics attributionMetrics =
                  accountPeriodMetrics.get(account.getAccountId());
              BigDecimal periodProfit =
                  attributionMetrics != null && attributionMetrics.hasHistory()
                      ? BigDecimal.valueOf(attributionMetrics.profit)
                      : series != null && !series.portfolioCurve().isEmpty()
                          ? BigDecimal.valueOf(series.portfolioPl())
                          : null;
              BigDecimal periodReturn = decimal(returnPercent(series));
              BigDecimal localProfit = account.getProfitLocal();
              return account.toBuilder()
                  .profitBase(periodProfit)
                  .profitLocal(localProfit)
                  .profitLossPercent(periodReturn)
                  .build();
            })
        .toList();
  }

  private AccountBalance periodAccountBalancesTotal(
      List<AccountBalance> accounts,
      AccountBalance total,
      Benchmark benchmark,
      Map<Long, AccountPeriodMetrics> accountPeriodMetrics,
      boolean valuationComplete) {
    if (total == null) {
      return null;
    }
    if (!valuationComplete) {
      return withoutValuationReturns(total);
    }
    BigDecimal periodProfit =
        benchmark.isPortfolioPerformanceAvailable()
            ? BigDecimal.valueOf(benchmark.getPortfolioPl())
            : accounts.stream()
                .map(
                    account ->
                        account.getProfitBase() == null ? BigDecimal.ZERO : account.getProfitBase())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    BigDecimal periodReturn = decimal(returnPercent(benchmark));
    BigDecimal localProfit = null;
    return total.toBuilder()
        .profitBase(periodProfit)
        .profitLocal(localProfit)
        .profitLossPercent(periodReturn)
        .build();
  }

  private static AccountBalance withoutValuationReturns(AccountBalance account) {
    return account.toBuilder()
        .profitBase(null)
        .profitLocal(null)
        .profitLossPercent(null)
        .fxEffect(null)
        .build();
  }

  private Double returnPercent(Benchmark.AccountSeries series) {
    return series == null
        ? null
        : periodMetricsService.compoundAccountReturn(series.returnPctCurve());
  }

  private Double returnPercent(Benchmark benchmark) {
    return benchmark.getPortfolioReturnCurve() == null
            || benchmark.getPortfolioReturnCurve().isEmpty()
        ? null
        : benchmark.getPortfolioReturnPct();
  }

  private static BigDecimal decimal(Double value) {
    return value == null ? null : BigDecimal.valueOf(value);
  }

  private Map<Long, AccountPeriodMetrics> accountPeriodMetrics(Performance performance) {
    Map<Long, AccountPeriodMetrics> metrics = new LinkedHashMap<>();
    if (performance == null || performance.getMonthlyAttributions() == null) {
      return metrics;
    }
    performance
        .getMonthlyAttributions()
        .forEach(
            (period, attribution) -> {
              if (attribution.accounts() == null) {
                return;
              }
              attribution
                  .accounts()
                  .forEach(
                      contribution -> {
                        try {
                          Long accountId = Long.valueOf(contribution.accountId());
                          AccountPeriodMetrics metric =
                              metrics.computeIfAbsent(
                                  accountId, ignored -> new AccountPeriodMetrics());
                          boolean validObservation =
                              Math.abs(contribution.openingValue()) > 0.005
                                  || Math.abs(contribution.closingValue()) > 0.005;
                          if (!metric.started && !validObservation) {
                            return;
                          }
                          metric.started = true;
                          metric.profit += contribution.monthlyProfit();
                        } catch (NumberFormatException ignored) {
                          // Non-account attribution labels cannot identify a popup row.
                        }
                      });
            });
    return metrics;
  }

  private static final class AccountPeriodMetrics {
    private double profit;
    private boolean started;

    private boolean hasHistory() {
      return started;
    }
  }

  private double round(double value) {
    return Math.round(value * 100.0) / 100.0;
  }

  private List<InstrumentPerformance> topLosers(Portfolio portfolio) {
    return top(portfolio, false);
  }

  private List<InstrumentPerformance> top(Portfolio portfolio, boolean gainers) {
    if (portfolio.getPerformancePerSymbol() == null) {
      return List.of();
    }
    Comparator<InstrumentPerformance> order =
        Comparator.comparingDouble(InstrumentPerformance::getTotal);
    List<InstrumentPerformance> matching =
        portfolio.getPerformancePerSymbol().stream()
            .filter(row -> gainers ? row.getTotal() >= 0 : row.getTotal() < 0)
            .sorted(gainers ? order.reversed() : order)
            .toList();
    if (matching.size() <= ATTRIBUTION_NAMED_LIMIT) {
      return matching;
    }

    List<InstrumentPerformance> result =
        new ArrayList<>(matching.subList(0, ATTRIBUTION_NAMED_LIMIT));
    result.add(otherPerformance(matching.subList(ATTRIBUTION_NAMED_LIMIT, matching.size())));
    return List.copyOf(result);
  }

  private InstrumentPerformance otherPerformance(List<InstrumentPerformance> rows) {
    return new InstrumentPerformance(
        "Other",
        rows.stream().mapToDouble(InstrumentPerformance::getClosedProfit).sum(),
        rows.stream().mapToDouble(InstrumentPerformance::getUnrealizedProfit).sum(),
        rows.stream().mapToDouble(InstrumentPerformance::getTotal).sum(),
        rows.stream().mapToDouble(InstrumentPerformance::getDividends).sum(),
        rows.stream().mapToDouble(InstrumentPerformance::getWithholdingTax).sum(),
        rows.stream().mapToDouble(InstrumentPerformance::getMarketValue).sum(),
        rows.stream().mapToDouble(InstrumentPerformance::getCostBasis).sum());
  }

  private record PeriodPerformance(
      double profit,
      Double returnPct,
      double deposits,
      double withdrawals,
      double netExternalFlow,
      double realizedProfit,
      double dividends,
      double taxes,
      double interest,
      double averageEquity) {

    double incomeTotal() {
      return dividends + taxes + interest;
    }
  }
}
