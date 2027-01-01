package com.smartbox.investory.retirement.simulation;

import com.smartbox.investory.profile.api.model.EconomicBucket;
import com.smartbox.investory.profile.api.model.InvestmentProfile;
import com.smartbox.investory.profile.api.model.ProjectedLongTermAsset;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Forecast-only principal. Transfers occur at year end after projected spending. */
public final class BondReinvestmentLedger {
  private final Map<Long, ProjectedLongTermAsset> assets = new LinkedHashMap<>();
  private Map<Long, BigDecimal> principal = new LinkedHashMap<>();
  private final Set<Long> handedOff = new HashSet<>();

  BondReinvestmentLedger(InvestmentProfile profile) {
    for (var asset : profile.longTermPlanningState().assets()) {
      if (asset.bucket() == EconomicBucket.FIXED_INCOME && asset.id() != null) {
        assets.put(asset.id(), asset);
        principal.put(asset.id(), asset.currentValue());
      }
    }
  }

  /** Carry paid-down coupons and consumed overrides across the CURRENT / PROJECTED boundary. */
  public static Map<Long, ProjectedLongTermAsset> closingFacts(
      InvestmentProfile profile, com.smartbox.investory.retirement.api.model.SimulationYear year) {
    var ledger = new BondReinvestmentLedger(profile);
    if (ledger.assets.isEmpty()) return Map.of();
    var funding = year.funding();
    var available = year.fixedIncomeStart().add(year.capitalizedBondReturn());
    ledger.closeYear(
        year.year(),
        available,
        funding.longTermFunding(),
        available.subtract(funding.longTermFunding()),
        funding.reserveStart().subtract(funding.reserveWithdrawal()));
    Map<Long, ProjectedLongTermAsset> facts = new LinkedHashMap<>();
    for (var asset : ledger.assets.values()) {
      var amount = ledger.principal.get(asset.id());
      if (ledger.handedOff.contains(asset.id())) {
        var draft = asset.reinvestment();
        facts.put(
            asset.id(),
            new ProjectedLongTermAsset(
                asset.id(),
                asset.name(),
                asset.bucket(),
                asset.currency(),
                amount,
                asset.liquidity(),
                java.util.List.of(
                    new ProjectedLongTermAsset.Period(
                        null,
                        null,
                        amount.multiply(draft.interestRate()),
                        BigDecimal.ZERO,
                        null,
                        null,
                        false)),
                asset.rentalContracts(),
                draft.maturityDate(),
                null));
      } else {
        facts.put(asset.id(), asset.withCurrentValue(amount));
      }
    }
    return facts;
  }

  static boolean needed(InvestmentProfile profile) {
    return profile.longTermPlanningState().assets().stream()
        .anyMatch(a -> a.bucket() == EconomicBucket.FIXED_INCOME && a.id() != null);
  }

  BigDecimal cashIncome(int year) {
    BigDecimal income = BigDecimal.ZERO;
    for (var entry : assets.entrySet()) {
      var asset = entry.getValue();
      var amount = principal.get(entry.getKey());
      if (amount.signum() == 0) continue;
      if (handedOff.contains(entry.getKey())) {
        income = income.add(amount.multiply(asset.reinvestment().interestRate()));
      } else if (asset.currentValue().signum() > 0) {
        var payout =
            com.smartbox.investory.retirement.api.model.FrozenBondCashFlowProjection
                .periodCashIncome(asset, year);
        income =
            income.add(
                payout.multiply(amount).divide(asset.currentValue(), 12, RoundingMode.HALF_UP));
      }
    }
    return income;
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
    // Release excess before funding increases, independent of source display order.
    var overrides =
        assets.entrySet().stream()
            .filter(e -> e.getValue().reinvestment() != null)
            .sorted(
                java.util.Comparator.comparing(
                        (Map.Entry<Long, ProjectedLongTermAsset> e) ->
                            e.getValue().reinvestment().value().subtract(principal.get(e.getKey())))
                    .thenComparing(Map.Entry::getKey))
            .toList();
    for (var entry : overrides) {
      var asset = entry.getValue();
      if (handedOff.contains(entry.getKey())
          || asset.maturityDate() == null
          || asset.maturityDate().getYear() > year) continue;
      BigDecimal remaining = principal.get(entry.getKey());
      var handoff = ReinvestmentCapital.handoff(remaining, asset.reinvestment().value(), cash);
      bonds = bonds.subtract(remaining).add(handoff.reinvested());
      cash = handoff.cashEnd();
      principal.put(entry.getKey(), handoff.reinvested());
      handedOff.add(entry.getKey());
    }
    return new Transfer(bonds, cash);
  }

  record Transfer(BigDecimal bonds, BigDecimal cash) {}
}
