package com.smartbox.investory.app.bank;

import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Report;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.Group;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.SpendingBudget;
import com.smartbox.investory.retirement.api.RetirementPresentationApi;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.ui.retirement.simulation.SpendingComparisonReader;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Year;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AnnualCostsSpendingComparison implements SpendingComparisonReader {
  private final BankStatementLedger ledger;
  private final JdbcTemplate jdbc;
  private final BankSpendingReview spending;
  private final RetirementAnnualCostsApi costs;
  private final CurrencyConversion fx;
  private final RetirementPresentationApi presentation;

  public AnnualCostsSpendingComparison(
      BankStatementLedger ledger,
      JdbcTemplate jdbc,
      RetirementAnnualCostsApi costs,
      CurrencyConversion fx,
      @Qualifier("retirementPlanningApplicationService") RetirementPresentationApi presentation) {
    this.ledger = ledger;
    this.jdbc = jdbc;
    this.spending = new BankSpendingReview(jdbc);
    this.costs = costs;
    this.fx = fx;
    this.presentation = presentation;
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Comparison> load(
      long portfolioId, long planId, CurrencyType currency, Period period) {
    return loadAgainstBudget(portfolioId, planId, currency, period.from().getYear(), period);
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<Comparison> loadAgainstBudget(
      long portfolioId, long planId, CurrencyType currency, int budgetYear, Period period) {
    int year = period.from().getYear();
    return costs
        .findSpendingBudget(portfolioId, planId, budgetYear)
        .map(
            budget -> {
              var accounts = ledger.accounts(portfolioId);
              var yearBounds = Year.of(year);
              var yearStart = yearBounds.atDay(1);
              var yearEnd = yearBounds.atDay(yearBounds.length());
              var yearCoverage = ledger.statementCoverage(portfolioId, yearStart, yearEnd);
              var decisions = BankReviewEvidence.decisions(portfolioId, jdbc);
              var exclusions = BankReviewEvidence.normalizationExclusionIds(portfolioId, jdbc);
              var ledgerRows =
                  ledger.transactions(
                      portfolioId,
                      LocalDate.of(1, 1, 1),
                      exclusions.isEmpty()
                          ? AnnualBankCashFlows.transferEvidenceThrough(yearEnd)
                          : LocalDate.of(9999, 12, 31));
              var factualReport =
                  BankReviewEvidence.report(year, ledgerRows, decisions, accounts, yearCoverage);
              var report = withoutExcludedBookings(factualReport, exclusions);
              var through = period.observationThrough();
              boolean observationWindow = !through.isBefore(period.from());
              var coverage =
                  observationWindow
                      ? ledger.statementCoverage(portfolioId, period.from(), through)
                      : Map.<Long, Integer>of();
              var expected = BankReviewEvidence.expectedCoverage(accounts, coverage);
              var windows =
                  observationWindow
                      ? ledger.statementCoverageWindows(portfolioId, period.from(), through)
                      : List.<BankStatementLedger.CoverageWindow>of();
              var categoryNames =
                  spending.categories(portfolioId).stream()
                      .collect(
                          Collectors.toMap(
                              BankSpendingReview.Category::id, BankSpendingReview.Category::name));
              var assignments = spending.assignments(portfolioId);
              var displayedBudget = displayBudget(budget, currency);
              Function<Entry, BigDecimal> convert =
                  entry -> BankReviewEvidence.convert(entry, currency, fx);
              var result =
                  BankSpendingReview.monitor(
                      displayedBudget,
                      report,
                      assignments,
                      categoryNames,
                      period.from(),
                      through,
                      period.plannedMonths(),
                      period.includeAnnualExtras(),
                      !windows.isEmpty() || hasBookings(factualReport, period.from(), through),
                      convert);
              var cumulativeExtras =
                  extras(
                      portfolioId,
                      displayedBudget,
                      report,
                      factualReport,
                      assignments,
                      categoryNames,
                      yearStart,
                      period.from(),
                      through,
                      result,
                      convert);
              var externalEstimate =
                  period.completedFullYear()
                      ? BankAnnualExtraEstimate.read(
                              jdbc, portfolioId, year, yearCoverage, ledgerRows)
                          .filter(observation -> !observation.covered())
                          .map(
                              observation ->
                                  new ExternalAnnualEstimate(
                                      observation.item().amount(), observation.item().evidence()))
                          .orElse(null)
                      : null;
              var income =
                  householdIncome(
                      report, period.from(), through, result.hasObservations(), convert);
              long days = ChronoUnit.DAYS.between(period.from(), through) + 1;
              int complete =
                  observationWindow
                      ? (int) expected.values().stream().filter(count -> count == days).count()
                      : 0;
              int uncertain =
                  (int)
                      report.bookings().stream()
                          .filter(booking -> booking.kind() == Kind.REVIEW)
                          .filter(
                              booking ->
                                  !booking.entry().bookingDate().isBefore(period.from())
                                      && !booking.entry().bookingDate().isAfter(through))
                          .filter(
                              booking -> {
                                var decision = decisions.get(booking.entry().id());
                                return decision != null
                                    && decision.kind() == Kind.ESTIMATED_ALLOCATION;
                              })
                          .count();
              List<CommitmentMatch> commitmentMatches = List.of();
              var schedule = budget.commitmentSchedule();
              if (year == budgetYear
                  && schedule.commitments().stream().anyMatch(c -> c.bookingTitle() != null)) {
                var titles = new HashMap<EntryId, String>();
                for (var row : ledgerRows) {
                  if (row.title() != null && row.transaction().bookingDate().getYear() == year)
                    titles.put(new EntryId(row.statementId(), row.sourceOrdinal()), row.title());
                }
                commitmentMatches =
                    AnnualCostBookingMatcher.match(
                            year, currency, schedule, report.bookings(), titles, assignments)
                        .stream()
                        .filter(
                            match ->
                                !match.bookingDate().isBefore(period.from())
                                    && !match.bookingDate().isAfter(through))
                        .toList();
              }
              return new Comparison(
                  result.planName(),
                  result.rows(),
                  result.total(),
                  result.grossActual(),
                  result.missingFxCount(),
                  result.unassignedCount(),
                  result.unassignedAmount(),
                  result.unclassifiedCount(),
                  result.unclassifiedOutflow(),
                  result.estimatedCount(),
                  uncertain,
                  windows.stream()
                      .map(BankStatementLedger.CoverageWindow::from)
                      .min(Comparator.naturalOrder())
                      .orElse(null),
                  windows.stream()
                      .map(BankStatementLedger.CoverageWindow::through)
                      .max(Comparator.naturalOrder())
                      .orElse(null),
                  expected.size(),
                  complete,
                  result.hasObservations(),
                  commitmentMatches,
                  cumulativeExtras,
                  externalEstimate,
                  income);
            });
  }

  private AnnualExtras extras(
      long portfolioId,
      SpendingBudget budget,
      Report report,
      Report factualReport,
      Map<EntryId, BankSpendingReview.Assignment> assignments,
      Map<Long, String> categoryNames,
      LocalDate yearStart,
      LocalDate from,
      LocalDate through,
      Comparison comparison,
      Function<Entry, BigDecimal> convert) {
    if (through.isBefore(yearStart)) {
      return new AnnualExtras(yearStart, null, null, budget.annualExtras(), null);
    }
    var cumulative =
        yearStart.equals(from)
            ? comparison
            : BankSpendingReview.monitor(
                budget,
                report,
                assignments,
                categoryNames,
                yearStart,
                through,
                0,
                false,
                !ledger.statementCoverageWindows(portfolioId, yearStart, through).isEmpty()
                    || hasBookings(factualReport, yearStart, through),
                convert);
    var actual =
        cumulative.rows().stream()
            .filter(row -> "ANNUAL_EXTRA".equals(row.drillDownBucket()))
            .findFirst()
            .orElseThrow()
            .actual();
    return new AnnualExtras(
        yearStart,
        through,
        actual,
        budget.annualExtras(),
        actual == null ? null : budget.annualExtras().subtract(actual));
  }

  private static HouseholdIncome householdIncome(
      Report report,
      LocalDate from,
      LocalDate through,
      boolean observed,
      Function<Entry, BigDecimal> convert) {
    var total = BigDecimal.ZERO;
    int missing = 0;
    for (var booking : report.bookings()) {
      var entry = booking.entry();
      if (booking.kind() != Kind.INCOME
          || entry.bookingDate().isBefore(from)
          || entry.bookingDate().isAfter(through)) continue;
      try {
        total = total.add(convert.apply(entry));
      } catch (CurrencyConversionUnavailableException e) {
        missing++;
      }
    }
    return new HouseholdIncome(observed && missing == 0 ? total : null, missing);
  }

  private static boolean hasBookings(Report report, LocalDate from, LocalDate through) {
    return report.bookings().stream()
        .map(booking -> booking.entry().bookingDate())
        .anyMatch(date -> !date.isBefore(from) && !date.isAfter(through));
  }

  private static Report withoutExcludedBookings(Report report, Set<EntryId> exclusions) {
    var effective = report.effectiveExclusions(exclusions);
    if (effective.isEmpty()) return report;
    // The comparison consumes classified bookings and linked allocations, not raw annual totals.
    return new Report(
        report.totals(),
        report.needsReview().stream().filter(id -> !effective.contains(id)).toList(),
        report.bookings().stream()
            .filter(booking -> !effective.contains(booking.entry().id()))
            .toList(),
        report.adjustmentAllocations());
  }

  private SpendingBudget displayBudget(SpendingBudget budget, CurrencyType currency) {
    var groups =
        budget.groups().stream()
            .map(
                group ->
                    new Group(
                        group.id(),
                        group.name(),
                        presentation.toDisplay(group.monthlyAmount(), currency),
                        group.sortOrder(),
                        group.categoryId(),
                        group.categoryName()))
            .toList();
    return new SpendingBudget(
        budget.planName(),
        groups,
        presentation.toDisplay(budget.annualExtras(), currency),
        presentation.toDisplay(budget.otherMonthlyCosts(), currency));
  }
}
