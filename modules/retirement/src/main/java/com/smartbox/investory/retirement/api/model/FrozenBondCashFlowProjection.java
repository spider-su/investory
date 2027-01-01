package com.smartbox.investory.retirement.api.model;

import static com.smartbox.investory.shared.util.BigDecimalUtils.zeroIfNull;

import com.smartbox.investory.profile.api.model.EconomicBucket;
import com.smartbox.investory.profile.api.model.InvestmentProfile;
import com.smartbox.investory.profile.api.model.ProjectedLongTermAsset;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import org.springframework.stereotype.Component;

/** Evaluates bond cash-flow details from the immutable profile planning snapshot. */
@Component
public class FrozenBondCashFlowProjection {
  private static final BigDecimal ZERO = BigDecimal.ZERO;

  public BigDecimal cashIncome(
      InvestmentProfile profile, SimulationAssumptions assumptions, int year) {
    return frozenAssets(profile).stream()
        .filter(asset -> asset.bucket() == EconomicBucket.FIXED_INCOME)
        .map(asset -> periodCashIncome(asset, year))
        .reduce(ZERO, BigDecimal::add);
  }

  /** Returns the reviewed capitalized-return yield, or the explicit planning fallback. */
  public BigDecimal baseCapitalizedBondYield(
      InvestmentProfile profile, BigDecimal fallbackBondYield, int baselineYear) {
    BigDecimal bondCapital =
        frozenAssets(profile).stream()
            .filter(asset -> asset.bucket() == EconomicBucket.FIXED_INCOME)
            .map(asset -> zeroIfNull(asset.currentValue()))
            .reduce(ZERO, BigDecimal::add);
    BigDecimal capitalizedReturn =
        frozenAssets(profile).stream()
            .filter(asset -> asset.bucket() == EconomicBucket.FIXED_INCOME)
            .filter(asset -> hasCapitalizedReturn(asset, baselineYear))
            .map(asset -> activePeriodCapitalizedReturn(asset, baselineYear))
            .reduce(ZERO, BigDecimal::add);
    if (bondCapital.signum() == 0) return zeroIfNull(fallbackBondYield);
    if (hasFrozenBondAssets(profile) && capitalizedReturn.signum() == 0) return ZERO;
    return capitalizedReturn.signum() == 0
        ? zeroIfNull(fallbackBondYield)
        : capitalizedReturn.divide(bondCapital, 12, RoundingMode.HALF_UP);
  }

  public boolean hasCapitalizedBondYield(InvestmentProfile profile, int baselineYear) {
    return frozenAssets(profile).stream()
        .filter(asset -> asset.bucket() == EconomicBucket.FIXED_INCOME)
        .filter(asset -> hasCapitalizedReturn(asset, baselineYear))
        .map(asset -> activePeriodCapitalizedReturn(asset, baselineYear))
        .anyMatch(value -> value.signum() != 0);
  }

  public boolean hasCapitalizedBondYield(InvestmentProfile profile, int firstYear, int lastYear) {
    return frozenAssets(profile).stream()
        .filter(asset -> asset.bucket() == EconomicBucket.FIXED_INCOME)
        .anyMatch(
            asset -> {
              for (int year = firstYear; year <= lastYear; year++) {
                if (hasCapitalizedReturn(asset, year)) return true;
              }
              return false;
            });
  }

  /** True when the plan Bond return assumption applies to capital during a forward year. */
  public boolean hasPlanBondReturnExposure(InvestmentProfile profile, int firstYear, int lastYear) {
    if (firstYear > lastYear) return false;
    if (hasFrozenBondAssets(profile)) {
      return frozenAssets(profile).stream()
          .filter(asset -> asset.bucket() == EconomicBucket.FIXED_INCOME)
          .map(asset -> zeroIfNull(asset.currentValue()))
          .anyMatch(value -> value.signum() != 0);
    }
    return profile.allocations().stream()
        .anyMatch(a -> a.bucket() == EconomicBucket.FIXED_INCOME && a.isNonZero());
  }

  /** True when the frozen source snapshot contains explicit Bond assets. */
  public boolean hasFrozenBondAssets(InvestmentProfile profile) {
    return frozenAssets(profile).stream()
        .anyMatch(asset -> asset.bucket() == EconomicBucket.FIXED_INCOME);
  }

  private BigDecimal activePeriodCapitalizedReturn(ProjectedLongTermAsset asset, int baselineYear) {
    var period = activePeriod(asset, baselineYear);
    if (period == null) return ZERO;
    if (period.annualIncome() != null) return period.annualIncome();
    return zeroIfNull(asset.currentValue()).multiply(zeroIfNull(period.annualReturnRate()));
  }

  private static boolean hasCapitalizedReturn(ProjectedLongTermAsset asset, int year) {
    var period = activePeriod(asset, year);
    return period != null
        && period.annualIncome() == null
        && zeroIfNull(period.annualReturnRate()).signum() != 0;
  }

  private static ProjectedLongTermAsset.Period activePeriod(
      ProjectedLongTermAsset asset, int year) {
    LocalDate date = LocalDate.of(year, 12, 31);
    return asset.periods().stream()
        .filter(period -> period.validFrom() == null || !date.isBefore(period.validFrom()))
        .filter(period -> period.validTo() == null || !date.isAfter(period.validTo()))
        .findFirst()
        .orElse(null);
  }

  /**
   * Long-Term owns normalization. The profile planning state is the only source used by forward
   * simulation, so live edits cannot change a reviewed revision.
   */
  private static java.util.List<ProjectedLongTermAsset> frozenAssets(InvestmentProfile profile) {
    return profile.longTermPlanningState().assets();
  }

  /** Carry the last coupon across automatic rollovers, but not across unrelated period gaps. */
  public static BigDecimal periodCashIncome(ProjectedLongTermAsset asset, int year) {
    var period = activePeriod(asset, year);
    if (period == null && asset.maturityDate() != null && year >= asset.maturityDate().getYear()) {
      var lastDay = asset.maturityDate().minusDays(1);
      period =
          asset.periods().stream()
              .filter(p -> lastDay.equals(p.validTo()))
              .findFirst()
              .orElse(null);
    }
    return period == null ? ZERO : zeroIfNull(period.annualIncome());
  }
}
