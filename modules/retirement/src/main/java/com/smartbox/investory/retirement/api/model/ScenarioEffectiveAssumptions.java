package com.smartbox.investory.retirement.api.model;

import com.smartbox.investory.profile.api.model.InvestmentProfile;
import java.math.BigDecimal;

/** Scenario overlay applied to the frozen planning baseline for projected years. */
public record ScenarioEffectiveAssumptions(
    BigDecimal inflationRate,
    BigDecimal planBondReturnRate,
    BigDecimal rentalIncomeGrowthRate,
    BigDecimal spendingGrowthRate,
    BigDecimal bondReturnRate,
    BigDecimal capitalBondReturnRate,
    BigDecimal equityReturnRate) {
  public static ScenarioEffectiveAssumptions forScenario(
      InvestmentProfile profile,
      SimulationAssumptions assumptions,
      SimulationScenario scenario,
      int baselineYear) {
    SimulationScenarioSettings selected =
        SimulationScenarioSettings.forScenario(scenario, assumptions);
    // Frozen bonds with cash payouts do not also earn a synthetic capitalized plan yield.
    // Allocation-only bonds still use the plan rate as their fallback.
    BigDecimal capitalBondReturnRate =
        PlanningBuckets.baseBondYield(profile, assumptions.fixedIncomeReturnRate(), baselineYear);
    if (!new FrozenBondCashFlowProjection().hasFrozenBondAssets(profile)
        || PlanningBuckets.hasSourceBondYield(profile, baselineYear)) {
      capitalBondReturnRate =
          capitalBondReturnRate.add(
              selected.fixedIncomeReturnRate().subtract(assumptions.fixedIncomeReturnRate()));
    }
    return new ScenarioEffectiveAssumptions(
        selected.inflationRate(),
        capitalBondReturnRate,
        selected.effectiveRentalIncomeGrowthRate(),
        selected.effectiveSpendingGrowthRate(),
        selected.fixedIncomeReturnRate(),
        capitalBondReturnRate,
        selected.equityReturnRate());
  }
}
