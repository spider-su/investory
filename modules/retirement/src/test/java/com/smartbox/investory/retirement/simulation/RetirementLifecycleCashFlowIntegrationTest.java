package com.smartbox.investory.retirement.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import com.smartbox.investory.profile.api.model.InvestmentProfile;
import com.smartbox.investory.retirement.analysis.*;
import com.smartbox.investory.retirement.api.model.*;
import com.smartbox.investory.retirement.preview.*;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Lifecycle boundary contract for contributions, retirement, pension and one-off events. */
@DisplayName("Retirement Lifecycle Cash Flow Integration")
class RetirementLifecycleCashFlowIntegrationTest {

  @Test
  void calendarBudgetReplacesSpendingOnlyForItsOwnYear() {
    var assumptions =
        SimulationAssumptions.defaults(65, 67, 2026)
            .withRecurringSpending(bd("500"))
            .withRetirementAge(65)
            .withInflationRate(BigDecimal.ZERO)
            .withSpendingGrowthSpread(BigDecimal.ZERO)
            .toBuilder()
            .calendarBudgets(Map.of(2027, new AnnualSpendingBudget(bd("700"), bd("150"))))
            .build();

    var result =
        new RetirementSimulationService().simulate(profile(), assumptions, SimulationScenario.BASE);

    assertThat(year(result, 2026).totalExpenses()).isEqualByComparingTo("500");
    assertThat(year(result, 2027).totalExpenses()).isEqualByComparingTo("850");
    assertThat(year(result, 2028).totalExpenses()).isEqualByComparingTo("500");
  }

  @DisplayName("contributions Stop At Retirement And Events Apply At Lifecycle Boundaries")
  @Test
  void contributionsStopAtRetirementAndEventsApplyAtLifecycleBoundaries() {
    var service = new RetirementSimulationService();
    var profile = profile();
    var base =
        SimulationAssumptions.defaults(60, 67, 2026)
            .withRecurringSpending(bd("500"))
            .withInflationRate(BigDecimal.ZERO)
            .withSpendingGrowthSpread(BigDecimal.ZERO)
            .withRentalIncomeGrowthSpread(BigDecimal.ZERO)
            .withFixedIncomeReturnRate(BigDecimal.ZERO)
            .withEquityReturnRate(BigDecimal.ZERO)
            .withRetirementAge(62)
            .withAnnualEmploymentIncome(bd("1000"))
            .withAnnualPreRetirementContribution(bd("100"))
            .withAnnualPension(bd("300"))
            .withPensionStartAge(65);
    var assumptions =
        base.rebasedTo(
            60,
            2026,
            List.of(
                event(2028, "Retirement expense", "200", SimulationEventType.ONE_OFF_EXPENSE),
                event(2028, "Retirement gift", "50", SimulationEventType.ONE_OFF_INCOME),
                event(2031, "Pension-year income", "70", SimulationEventType.ONE_OFF_INCOME),
                event(2033, "Final-year expense", "100", SimulationEventType.ONE_OFF_EXPENSE)));

    var result = service.simulate(profile, assumptions, SimulationScenario.BASE);

    var lastWorking = year(result, 2027);
    assertThat(lastWorking.age()).isEqualTo(61);
    assertThat(lastWorking.employmentIncome()).isEqualByComparingTo("1000");
    assertThat(lastWorking.preRetirementContribution()).isEqualByComparingTo("100");
    assertThat(lastWorking.cashStart()).isEqualByComparingTo("10000");
    assertThat(lastWorking.cashEnd()).isEqualByComparingTo("10000");
    assertThat(lastWorking.equityEnd()).isEqualByComparingTo("1200");

    var retirement = year(result, 2028);
    assertThat(retirement.age()).isEqualTo(62);
    assertThat(retirement.employmentIncome()).isZero();
    assertThat(retirement.preRetirementContribution()).isZero();
    assertThat(retirement.equityStart()).isEqualByComparingTo(lastWorking.equityEnd());
    assertThat(retirement.eventExpenses()).isEqualByComparingTo("200");
    assertThat(retirement.eventIncome()).isEqualByComparingTo("50");
    assertThat(retirement.totalExpenses()).isEqualByComparingTo("700");
    assertThat(retirement.totalIncome()).isEqualByComparingTo("50");
    assertThat(retirement.requiredPortfolioFunding()).isEqualByComparingTo("650");

    var pension = year(result, 2031);
    assertThat(pension.age()).isEqualTo(65);
    assertThat(pension.pensionIncome()).isEqualByComparingTo("300");
    assertThat(pension.eventIncome()).isEqualByComparingTo("70");
    assertThat(pension.totalIncome()).isEqualByComparingTo("370");
    assertThat(pension.totalExpenses()).isEqualByComparingTo("500");

    var finalYear = year(result, 2033);
    assertThat(finalYear.age()).isEqualTo(67);
    assertThat(finalYear.eventExpenses()).isEqualByComparingTo("100");
    assertThat(finalYear.totalExpenses()).isEqualByComparingTo("600");
    assertThat(finalYear.pensionIncome()).isEqualByComparingTo("300");
  }

  private static SimulationYear year(SimulationResult result, int year) {
    return result.years().stream().filter(row -> row.year() == year).findFirst().orElseThrow();
  }

  private static SimulationEvent event(
      int year, String name, String amount, SimulationEventType type) {
    return new SimulationEvent(null, year, name, bd(amount), type, null);
  }

  private static InvestmentProfile profile() {
    return new InvestmentProfile(
        1L,
        CurrencyType.PLN,
        bd("11000"),
        BigDecimal.ZERO,
        bd("11000"),
        bd("10000"),
        BigDecimal.ZERO,
        List.of(),
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        new com.smartbox.investory.profile.api.model.ProfileAssetProjection(
            List.of(),
            java.math.BigDecimal.ZERO,
            0,
            com.smartbox.investory.shared.projection.ProjectionSource.PROJECTED),
        (bd("10000") == null ? java.math.BigDecimal.ZERO : bd("10000")),
        bd("11000")
            .subtract((bd("10000") == null ? java.math.BigDecimal.ZERO : bd("10000")))
            .max(java.math.BigDecimal.ZERO),
        com.smartbox.investory.testsupport.profile.ProfileIncomeSummaryFixtures.annualIncome(
            BigDecimal.ZERO,
            bd("11000"),
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            bd("11000")),
        com.smartbox.investory.profile.api.model.ProfileAllocationReconciliation.EMPTY);
  }

  private static BigDecimal bd(String value) {
    return new BigDecimal(value);
  }
}
