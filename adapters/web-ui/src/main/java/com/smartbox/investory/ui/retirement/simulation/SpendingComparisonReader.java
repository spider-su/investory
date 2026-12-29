package com.smartbox.investory.ui.retirement.simulation;

import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.SpendingBudget;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;
import java.util.Optional;

public interface SpendingComparisonReader {
  Optional<Comparison> load(long portfolioId, long planId, CurrencyType currency, Period period);

  Optional<Comparison> loadAgainstBudget(
      long portfolioId, long planId, CurrencyType currency, int budgetYear, Period period);

  Optional<SpendingBudget> savedBudget(
      long portfolioId, long planId, CurrencyType currency, int year);

  Comparison loadObserved(long portfolioId, CurrencyType currency, Period period);

  enum Window {
    FULL_YEAR,
    YEAR_TO_DATE,
    MONTH
  }

  record Period(
      LocalDate from,
      LocalDate through,
      int plannedMonths,
      boolean includeAnnualExtras,
      LocalDate asOf) {
    public Period(
        LocalDate from, LocalDate through, int plannedMonths, boolean includeAnnualExtras) {
      this(from, through, plannedMonths, includeAnnualExtras, through.plusDays(1));
    }

    public LocalDate observationThrough() {
      return through.isBefore(asOf) ? through : asOf;
    }

    public boolean completedFullYear() {
      return includeAnnualExtras
          && MonthDay.from(from).equals(MonthDay.of(1, 1))
          && from.getYear() == through.getYear()
          && MonthDay.from(through).equals(MonthDay.of(12, 31))
          && asOf.isAfter(through);
    }

    public BigDecimal plannedMonthEquivalent() {
      if (plannedMonths > 0
          && !includeAnnualExtras
          && from.getDayOfYear() == 1
          && through.getDayOfMonth() != through.lengthOfMonth()) {
        return BigDecimal.valueOf(plannedMonths - 1L)
            .add(
                BigDecimal.valueOf(through.getDayOfMonth())
                    .divide(BigDecimal.valueOf(through.lengthOfMonth()), 12, RoundingMode.HALF_UP));
      }
      return BigDecimal.valueOf(plannedMonths);
    }
  }

  record Row(
      Long categoryId,
      String label,
      BigDecimal planned,
      BigDecimal actual,
      BigDecimal estimated,
      BigDecimal variance,
      BigDecimal utilization,
      int bookings,
      boolean bookedEvidence,
      String drillDownBucket) {
    public String status() {
      if (variance == null) return "text-secondary";
      if (variance.signum() > 0) return "text-danger";
      return utilization != null && utilization.compareTo(BigDecimal.valueOf(90)) >= 0
          ? "text-warning"
          : "text-success";
    }
  }

  record CommitmentMatch(long categoryId, String label, LocalDate bookingDate) {}

  record AnnualExtras(
      LocalDate from,
      LocalDate through,
      BigDecimal actual,
      BigDecimal budget,
      BigDecimal remaining,
      BigDecimal estimated,
      ExternalAnnualEstimate external,
      List<Row> purposes) {
    public BigDecimal purposeScale() {
      return purposes.stream()
          .map(Row::actual)
          .filter(java.util.Objects::nonNull)
          .map(BigDecimal::abs)
          .max(BigDecimal::compareTo)
          .orElse(BigDecimal.ZERO);
    }

    public BigDecimal normalizedActual() {
      return actual == null || estimated == null || (external != null && external.amount() == null)
          ? null
          : actual.add(estimated).add(external == null ? BigDecimal.ZERO : external.amount());
    }

    public BigDecimal normalizedRemaining() {
      var value = normalizedActual();
      return value == null ? null : budget.subtract(value);
    }
  }

  record ExternalAnnualEstimate(BigDecimal amount, String evidence) {}

  record HouseholdIncome(BigDecimal actual, int missingFxCount) {}

  record ExcludedBooking(
      LocalDate date, String title, BigDecimal amount, String currency, String reason) {}

  record Comparison(
      String planName,
      List<Row> rows,
      Row total,
      BigDecimal grossActual,
      int missingFxCount,
      int unassignedCount,
      BigDecimal unassignedAmount,
      int unclassifiedCount,
      BigDecimal unclassifiedOutflow,
      int estimatedCount,
      int uncertainEstimateCount,
      LocalDate verifiedFrom,
      LocalDate verifiedThrough,
      int expectedAccounts,
      int fullyCoveredAccounts,
      boolean hasObservations,
      List<CommitmentMatch> commitmentMatches,
      AnnualExtras annualExtras,
      ExternalAnnualEstimate externalAnnualEstimate,
      HouseholdIncome householdIncome,
      List<Row> extraPurposes,
      List<ExcludedBooking> excludedBookings,
      int unresolvedAdjustments) {
    public Comparison(
        String planName,
        List<Row> rows,
        Row total,
        BigDecimal grossActual,
        int missingFxCount,
        int unassignedCount,
        BigDecimal unassignedAmount,
        int unclassifiedCount,
        BigDecimal unclassifiedOutflow,
        int estimatedCount,
        int uncertainEstimateCount,
        LocalDate verifiedFrom,
        LocalDate verifiedThrough,
        int expectedAccounts,
        int fullyCoveredAccounts,
        boolean hasObservations) {
      this(
          planName,
          rows,
          total,
          grossActual,
          missingFxCount,
          unassignedCount,
          unassignedAmount,
          unclassifiedCount,
          unclassifiedOutflow,
          estimatedCount,
          uncertainEstimateCount,
          verifiedFrom,
          verifiedThrough,
          expectedAccounts,
          fullyCoveredAccounts,
          hasObservations,
          List.of(),
          null,
          null,
          null,
          List.of(),
          List.of(),
          0);
    }
  }
}
