package com.smartbox.investory.ui.retirement.simulation;

import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;
import java.util.Optional;

public interface SpendingComparisonReader {
  Optional<Comparison> load(long portfolioId, long planId, CurrencyType currency, Period period);

  Optional<Comparison> loadAgainstBudget(
      long portfolioId, long planId, CurrencyType currency, int budgetYear, Period period);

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
      BigDecimal remaining) {}

  record ExternalAnnualEstimate(BigDecimal amount, String evidence) {}

  record HouseholdIncome(BigDecimal actual, int missingFxCount) {}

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
      HouseholdIncome householdIncome) {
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
          null);
    }
  }
}
