package com.smartbox.investory.app.bank;

import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.Group;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.SpendingBudget;
import com.smartbox.investory.retirement.api.RetirementPresentationApi;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.ui.retirement.simulation.SpendingComparisonReader;
import java.time.LocalDate;
import java.time.Year;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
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
              var yearCoverage =
                  ledger.statementCoverage(
                      portfolioId, yearBounds.atDay(1), yearBounds.atDay(yearBounds.length()));
              var decisions = BankReviewEvidence.decisions(portfolioId, jdbc);
              var ledgerRows =
                  ledger.transactions(
                      portfolioId,
                      LocalDate.of(1, 1, 1),
                      AnnualBankCashFlows.transferEvidenceThrough(
                          yearBounds.atDay(yearBounds.length())));
              var report =
                  BankReviewEvidence.report(year, ledgerRows, decisions, accounts, yearCoverage);
              var coverage = ledger.statementCoverage(portfolioId, period.from(), period.through());
              var expected = BankReviewEvidence.expectedCoverage(accounts, coverage);
              var windows =
                  ledger.statementCoverageWindows(portfolioId, period.from(), period.through());
              var categoryNames =
                  spending.categories(portfolioId).stream()
                      .collect(
                          Collectors.toMap(
                              BankSpendingReview.Category::id, BankSpendingReview.Category::name));
              var assignments = spending.assignments(portfolioId);
              var result =
                  BankSpendingReview.monitor(
                      displayBudget(budget, currency),
                      report,
                      assignments,
                      categoryNames,
                      period.from(),
                      period.through(),
                      period.plannedMonths(),
                      period.includeAnnualExtras(),
                      !windows.isEmpty(),
                      entry -> BankReviewEvidence.convert(entry, currency, fx));
              long days = ChronoUnit.DAYS.between(period.from(), period.through()) + 1;
              int complete =
                  (int) expected.values().stream().filter(count -> count == days).count();
              int uncertain =
                  (int)
                      report.bookings().stream()
                          .filter(booking -> booking.kind() == Kind.REVIEW)
                          .filter(
                              booking ->
                                  !booking.entry().bookingDate().isBefore(period.from())
                                      && !booking.entry().bookingDate().isAfter(period.through()))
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
                                    && !match.bookingDate().isAfter(period.through()))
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
                  commitmentMatches);
            });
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
