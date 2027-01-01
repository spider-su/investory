package com.smartbox.investory.retirement.simulation;

import com.smartbox.investory.profile.api.model.EconomicBucket;
import com.smartbox.investory.profile.api.model.InvestmentProfile;
import com.smartbox.investory.profile.api.model.ProjectedLongTermAsset;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

/** Forecast-only principal. Transfers occur at year end after projected spending. */
final class BondReinvestmentLedger {
  private final Map<Long, ProjectedLongTermAsset> assets = new LinkedHashMap<>();
  private Map<Long, BigDecimal> principal = new LinkedHashMap<>();
  private final Map<Long, Boolean> handedOff = new LinkedHashMap<>();

  BondReinvestmentLedger(InvestmentProfile profile) {
    for (var asset : profile.longTermPlanningState().assets()) {
      if (asset.bucket() == EconomicBucket.FIXED_INCOME && asset.id() != null) {
        assets.put(asset.id(), asset);
        principal.put(asset.id(), asset.currentValue());
      }
    }
  }

  static boolean needed(InvestmentProfile profile) {
    return profile.longTermPlanningState().assets().stream()
        .anyMatch(a -> a.reinvestment() != null);
  }

  BigDecimal cashIncome(int year) {
    BigDecimal income = BigDecimal.ZERO;
    LocalDate start = LocalDate.of(year, 1, 1), end = start.plusYears(1);
    for (var entry : assets.entrySet()) {
      var asset = entry.getValue();
      var amount = principal.get(entry.getKey());
      if (amount.signum() == 0) continue;
      if (handedOff.containsKey(entry.getKey())) {
        var draft = asset.reinvestment();
        if (draft != null)
          income =
              income.add(
                  amount
                      .multiply(draft.interestRate())
                      .multiply(fraction(start, end, draft.maturityDate())));
      } else {
        for (var period : asset.periods()) {
          if (period.annualIncome() == null || asset.currentValue().signum() == 0) continue;
          LocalDate from =
              period.validFrom() == null || period.validFrom().isBefore(start)
                  ? start
                  : period.validFrom();
          LocalDate to = period.validTo() == null ? end : period.validTo().plusDays(1);
          if (to.isAfter(end)) to = end;
          if (to.isAfter(from))
            income =
                income.add(
                    period
                        .annualIncome()
                        .multiply(amount)
                        .divide(asset.currentValue(), 12, java.math.RoundingMode.HALF_UP)
                        .multiply(fraction(from, end, to)));
        }
      }
    }
    return income;
  }

  private static BigDecimal fraction(LocalDate start, LocalDate end, LocalDate until) {
    if (until == null || !until.isBefore(end)) return BigDecimal.ONE;
    if (!until.isAfter(start)) return BigDecimal.ZERO;
    return BigDecimal.valueOf(ChronoUnit.DAYS.between(start, until))
        .divide(
            BigDecimal.valueOf(ChronoUnit.DAYS.between(start, end)),
            12,
            java.math.RoundingMode.HALF_UP);
  }

  /** Allocate withdrawals across tracked and newly allocated aggregate bond capital. */
  Transfer closeYear(
      int year,
      BigDecimal bondBeforeWithdrawal,
      BigDecimal withdrawal,
      BigDecimal bondsEnd,
      BigDecimal cashEnd) {
    BigDecimal tracked = principal.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    BigDecimal other = bondBeforeWithdrawal.subtract(tracked).max(BigDecimal.ZERO);
    var all = new LinkedHashMap<>(principal);
    all.put(Long.MIN_VALUE, other);
    BigDecimal total = tracked.add(other);
    if (total.signum() > 0)
      all = new LinkedHashMap<>(ReinvestmentCapital.withdrawProRata(all, withdrawal.min(total)));
    all.remove(Long.MIN_VALUE);
    principal = all;
    BigDecimal bonds = bondsEnd, cash = cashEnd;
    for (var entry : assets.entrySet()) {
      var asset = entry.getValue();
      if (asset.reinvestment() == null
          || handedOff.containsKey(entry.getKey())
          || asset.maturityDate() == null
          || asset.maturityDate().getYear() > year) continue;
      BigDecimal remaining = principal.get(entry.getKey());
      var handoff = ReinvestmentCapital.handoff(remaining, asset.reinvestment().value(), cash);
      bonds = bonds.subtract(remaining).add(handoff.reinvested());
      cash = handoff.cashEnd();
      principal.put(entry.getKey(), handoff.reinvested());
      handedOff.put(entry.getKey(), true);
    }
    return new Transfer(bonds, cash);
  }

  record Transfer(BigDecimal bonds, BigDecimal cash) {}
}
