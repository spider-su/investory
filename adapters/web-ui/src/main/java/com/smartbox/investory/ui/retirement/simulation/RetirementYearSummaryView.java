package com.smartbox.investory.ui.retirement.simulation;

import com.smartbox.investory.retirement.api.RetirementFinancialCalculations;
import com.smartbox.investory.retirement.api.model.*;
import com.smartbox.investory.retirement.api.model.PlanningTimeline;
import com.smartbox.investory.retirement.api.model.PlanningTimelineMoney;
import com.smartbox.investory.retirement.api.model.PlanningTimelineState;
import com.smartbox.investory.retirement.api.model.PlanningTimelineYear;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Compact, user-facing summary of one authoritative yearly projection row. */
public record RetirementYearSummaryView(
    int year,
    int age,
    String state,
    BigDecimal spending,
    BigDecimal income,
    BigDecimal netCash,
    BucketSummary cash,
    BucketSummary bonds,
    BucketSummary equities,
    BucketSummary realEstate,
    String status) {

  public record BucketSummary(
      BigDecimal startValue,
      BigDecimal annualValue,
      BigDecimal endValue,
      BigDecimal contributionValue) {
    public BucketSummary(BigDecimal startValue, BigDecimal annualValue, BigDecimal endValue) {
      this(startValue, annualValue, endValue, null);
    }
  }

  public BigDecimal incomeShortfall() {
    return netCash == null || netCash.signum() >= 0 ? BigDecimal.ZERO : netCash.negate();
  }

  public BigDecimal incomeSurplus() {
    return netCash == null || netCash.signum() <= 0 ? BigDecimal.ZERO : netCash;
  }

  /** Sum of the annual cash, bond, and equity values. */
  public BigDecimal annualIncome() {
    if (cash.annualValue() == null && bonds.annualValue() == null && equities.annualValue() == null)
      return null;
    return zero(cash.annualValue())
        .add(zero(bonds.annualValue()))
        .add(zero(equities.annualValue()));
  }

  /** Net cash after planned bond and equity returns are included. */
  public BigDecimal gapAfterInvestmentReturns() {
    return netCash == null || annualIncome() == null
        ? null
        : netCash.add(zero(bonds.annualValue())).add(zero(equities.annualValue()));
  }

  private static BigDecimal zero(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }

  public static Map<Integer, RetirementYearSummaryView> from(
      PlanningTimeline timeline, Map<Integer, PlanningTimelineMoney> moneyByYear) {
    Map<Integer, RetirementYearSummaryView> result = new LinkedHashMap<>();
    for (PlanningTimelineYear row : timeline.years()) {
      PlanningTimelineMoney money = moneyByYear.get(row.year());
      BigDecimal spending = money == null ? null : money.annualCosts();
      BigDecimal income = money == null ? null : money.totalIncome();
      BigDecimal netCash = RetirementFinancialCalculations.difference(income, spending);
      BigDecimal equityContribution =
          switch (row.state()) {
            case LIVE -> row.current() == null ? null : row.current().projectedEquityContribution();
            case PROJECTED ->
                row.projection() == null ? null : row.projection().preRetirementContribution();
            case ACTUAL, NEEDS_REVIEW -> null;
          };
      String state = stateLabel(row.state());
      String status = statusLabel(row);
      result.put(
          row.year(),
          new RetirementYearSummaryView(
              row.year(),
              row.age(),
              state,
              spending,
              income,
              netCash,
              new BucketSummary(
                  money == null ? null : money.cashStart(),
                  null,
                  money == null ? null : money.cashEnd()),
              new BucketSummary(
                  money == null ? null : money.bondsStart(),
                  money == null ? null : money.bondReturn(),
                  money == null ? null : money.bondsEnd()),
              new BucketSummary(
                  money == null ? null : money.equitiesStart(),
                  money == null ? null : money.equityReturn(),
                  money == null ? null : money.equitiesEnd(),
                  equityContribution),
              new BucketSummary(
                  money == null ? null : money.realEstateStart(),
                  money == null ? null : money.rentalIncome(),
                  money == null ? null : money.realEstateEnd()),
              status));
    }
    return Collections.unmodifiableMap(result);
  }

  private static String stateLabel(PlanningTimelineState state) {
    return switch (state) {
      case ACTUAL, NEEDS_REVIEW -> "Actual";
      case LIVE -> "Live";
      case PROJECTED -> "Projected";
    };
  }

  private static String statusLabel(PlanningTimelineYear row) {
    return switch (row.state()) {
      case ACTUAL, NEEDS_REVIEW -> "Actual";
      case LIVE -> "Live";
      case PROJECTED ->
          row.projection() != null && row.projection().failed() ? "Unfunded" : "Funded";
    };
  }
}
