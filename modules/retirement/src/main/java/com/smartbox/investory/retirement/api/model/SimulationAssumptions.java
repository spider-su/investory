package com.smartbox.investory.retirement.api.model;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Retirement-owned lifecycle and cash-flow assumptions.
 *
 * <p>The asset-specific return, funding-strategy, and harvest components are part of the simulation
 * assumption contract and are used by scenario and persistence flows.
 */
public record SimulationAssumptions(
    int currentAge,
    int endAge,
    BigDecimal annualLivingExpenses,
    BigDecimal inflationRate,
    BigDecimal fixedIncomeReturnRate,
    BigDecimal equityReturnRate,
    Integer pensionStartAge,
    BigDecimal annualPension,
    BigDecimal capitalGainTaxRate,
    int startYear,
    BigDecimal annualDiscretionaryExpenses,
    List<SimulationEvent> futureEvents,
    BigDecimal rentalIncomeGrowthSpread,
    BigDecimal spendingGrowthSpread,
    RetirementFundingPolicy fundingPolicy,
    int retirementAge,
    BigDecimal annualEmploymentIncome,
    BigDecimal annualPreRetirementContribution,
    ExpenseProfile expenseProfile,
    Map<Integer, AnnualSpendingBudget> calendarBudgets) {

  public int retirementYear() {
    return planStartYear() + retirementAge() - ageAtPlanStart();
  }

  public static final BigDecimal DEFAULT_RENTAL_INCOME_GROWTH_SPREAD = new BigDecimal("0.020");
  public static final BigDecimal DEFAULT_SPENDING_GROWTH_SPREAD = new BigDecimal("0.025");
  public static final BigDecimal DEFAULT_SAFE_RESERVE_YEARS = new BigDecimal("5");
  public static final BigDecimal DEFAULT_EQUITY_HARVEST_MINIMUM_RETURN_RATE =
      new BigDecimal("0.07");
  public static final BigDecimal DEFAULT_EQUITY_GAIN_HARVEST_RATE = new BigDecimal("0.75");
  public static final List<RetirementFundingSource> DEFAULT_FUNDING_ORDER =
      List.of(
          RetirementFundingSource.RESERVE,
          RetirementFundingSource.LONG_TERM,
          RetirementFundingSource.INVESTMENT);

  public SimulationAssumptions {
    if (currentAge < 0 || endAge < currentAge)
      throw new IllegalArgumentException("Invalid simulation ages");
    // A rebased forward context may begin after the absolute retirement age.
    if (retirementAge < 0 || retirementAge > endAge)
      throw new IllegalArgumentException("Invalid retirement age");
    for (BigDecimal rate :
        new BigDecimal[] {inflationRate, fixedIncomeReturnRate, equityReturnRate})
      if (rate == null || rate.compareTo(BigDecimal.ONE.negate()) < 0)
        throw new IllegalArgumentException("Invalid simulation rate");
    if (capitalGainTaxRate == null
        || capitalGainTaxRate.signum() < 0
        || capitalGainTaxRate.compareTo(BigDecimal.ONE) > 0)
      throw new IllegalArgumentException("Invalid capital-gains tax rate");
    if (rentalIncomeGrowthSpread == null
        || spendingGrowthSpread == null
        || SimulationScenarioSettings.effectiveGrowthRate(inflationRate, rentalIncomeGrowthSpread)
                .compareTo(BigDecimal.ONE.negate())
            < 0
        || SimulationScenarioSettings.effectiveGrowthRate(inflationRate, spendingGrowthSpread)
                .compareTo(BigDecimal.ONE.negate())
            < 0) throw new IllegalArgumentException("Invalid effective growth rate");
    Objects.requireNonNull(fundingPolicy, "fundingPolicy");
    if (expenseProfile == null) throw new IllegalArgumentException("Invalid expense profile");
    if (annualLivingExpenses == null
        || annualLivingExpenses.signum() < 0
        || annualDiscretionaryExpenses == null
        || annualDiscretionaryExpenses.signum() < 0
        || annualPension == null
        || annualPension.signum() < 0
        || annualEmploymentIncome == null
        || annualEmploymentIncome.signum() < 0
        || annualPreRetirementContribution == null
        || annualPreRetirementContribution.signum() < 0
        || futureEvents == null) throw new IllegalArgumentException("Invalid simulation cash flow");
    futureEvents = List.copyOf(futureEvents);
    calendarBudgets = calendarBudgets == null ? Map.of() : Map.copyOf(calendarBudgets);
  }

  public SimulationAssumptions(
      int currentAge,
      int endAge,
      BigDecimal annualLivingExpenses,
      BigDecimal inflationRate,
      BigDecimal fixedIncomeReturnRate,
      BigDecimal equityReturnRate,
      Integer pensionStartAge,
      BigDecimal annualPension,
      BigDecimal capitalGainTaxRate,
      int startYear,
      BigDecimal annualDiscretionaryExpenses,
      List<SimulationEvent> futureEvents,
      BigDecimal rentalIncomeGrowthSpread,
      BigDecimal spendingGrowthSpread,
      RetirementFundingPolicy fundingPolicy,
      int retirementAge,
      BigDecimal annualEmploymentIncome,
      BigDecimal annualPreRetirementContribution,
      ExpenseProfile expenseProfile) {
    this(
        currentAge,
        endAge,
        annualLivingExpenses,
        inflationRate,
        fixedIncomeReturnRate,
        equityReturnRate,
        pensionStartAge,
        annualPension,
        capitalGainTaxRate,
        startYear,
        annualDiscretionaryExpenses,
        futureEvents,
        rentalIncomeGrowthSpread,
        spendingGrowthSpread,
        fundingPolicy,
        retirementAge,
        annualEmploymentIncome,
        annualPreRetirementContribution,
        expenseProfile,
        Map.of());
  }

  /** Compatibility constructor for the persisted/API funding-policy shape. */
  public SimulationAssumptions(
      int currentAge,
      int endAge,
      BigDecimal annualLivingExpenses,
      BigDecimal inflationRate,
      BigDecimal fixedIncomeReturnRate,
      BigDecimal equityReturnRate,
      Integer pensionStartAge,
      BigDecimal annualPension,
      BigDecimal capitalGainTaxRate,
      int startYear,
      BigDecimal annualDiscretionaryExpenses,
      List<SimulationEvent> futureEvents,
      BigDecimal rentalIncomeGrowthSpread,
      BigDecimal spendingGrowthSpread,
      SimulationFundingStrategy fundingStrategy,
      BigDecimal safeReserveYears,
      BigDecimal equityHarvestMinimumReturnRate,
      BigDecimal equityGainHarvestRate,
      boolean allowEmergencyEquityWithdrawal,
      int retirementAge,
      BigDecimal annualEmploymentIncome,
      BigDecimal annualPreRetirementContribution,
      List<RetirementFundingSource> fundingOrder,
      ExpenseProfile expenseProfile) {
    this(
        currentAge,
        endAge,
        annualLivingExpenses,
        inflationRate,
        fixedIncomeReturnRate,
        equityReturnRate,
        pensionStartAge,
        annualPension,
        capitalGainTaxRate,
        startYear,
        annualDiscretionaryExpenses,
        futureEvents,
        rentalIncomeGrowthSpread,
        spendingGrowthSpread,
        new RetirementFundingPolicy(
            fundingStrategy,
            safeReserveYears,
            equityHarvestMinimumReturnRate,
            equityGainHarvestRate,
            allowEmergencyEquityWithdrawal,
            fundingOrder),
        retirementAge,
        annualEmploymentIncome,
        annualPreRetirementContribution,
        expenseProfile);
  }

  /** The persisted age is the age at the plan start year, not an independently changing age. */
  public int ageAtPlanStart() {
    return currentAge;
  }

  /** The persisted start year is the temporal anchor for every derived planning year. */
  public int planStartYear() {
    return startYear;
  }

  /** Compatibility projection for REST/editor consumers. */
  public SimulationFundingStrategy fundingStrategy() {
    return fundingPolicy.fundingStrategy();
  }

  public BigDecimal safeReserveYears() {
    return fundingPolicy.reserveTargetYears();
  }

  public BigDecimal equityHarvestMinimumReturnRate() {
    return fundingPolicy.equityHarvestThresholdRate();
  }

  public BigDecimal equityGainHarvestRate() {
    return fundingPolicy.equityHarvestShare();
  }

  public boolean allowEmergencyEquityWithdrawal() {
    return fundingPolicy.allowEmergencyEquityWithdrawal();
  }

  public List<RetirementFundingSource> fundingOrder() {
    return fundingPolicy.fundingOrder();
  }

  /** Named copy boundary. Use this instead of reconstructing this record positionally. */
  public Builder toBuilder() {
    return new Builder(this);
  }

  /** Nominal rental growth: economy-wide inflation plus the persisted rental spread. */
  public BigDecimal effectiveRentalIncomeGrowthRate() {
    return SimulationScenarioSettings.effectiveGrowthRate(inflationRate, rentalIncomeGrowthSpread);
  }

  /** Nominal spending growth: economy-wide inflation plus the persisted spending spread. */
  public BigDecimal effectiveSpendingGrowthRate() {
    return SimulationScenarioSettings.effectiveGrowthRate(inflationRate, spendingGrowthSpread);
  }

  /** Combined annual spending used by planning and simulation consumers. */
  public BigDecimal annualSpending() {
    return annualLivingExpenses.add(annualDiscretionaryExpenses);
  }

  public static SimulationAssumptions defaults(int currentAge, int endAge, int startYear) {
    return new SimulationAssumptions(
        currentAge,
        endAge,
        new BigDecimal("180000"),
        new BigDecimal("0.025"),
        new BigDecimal("0.040"),
        new BigDecimal("0.060"),
        null,
        BigDecimal.ZERO,
        new BigDecimal("0.19"),
        startYear,
        BigDecimal.ZERO,
        List.of(),
        DEFAULT_RENTAL_INCOME_GROWTH_SPREAD,
        DEFAULT_SPENDING_GROWTH_SPREAD,
        RetirementFundingPolicy.defaults(),
        currentAge,
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        ExpenseProfile.EMPTY);
  }

  /** Derive recurring spending while preserving the current living/discretionary proportion. */
  public SimulationAssumptions withRecurringSpending(BigDecimal recurringSpending) {
    return toBuilder().recurringSpending(recurringSpending).build();
  }

  public boolean pensionStartsAtOrBefore(int age) {
    return pensionStartAge != null && age >= pensionStartAge;
  }

  public SimulationAssumptions withSpendingGrowthSpread(BigDecimal value) {
    return toBuilder().spendingGrowthSpread(value).build();
  }

  public SimulationAssumptions withInflationRate(BigDecimal value) {
    return toBuilder().inflationRate(value).build();
  }

  public SimulationAssumptions withRentalIncomeGrowthSpread(BigDecimal value) {
    return toBuilder().rentalIncomeGrowthSpread(value).build();
  }

  public SimulationAssumptions withEquityReturnRate(BigDecimal value) {
    return toBuilder().equityReturnRate(value).build();
  }

  public SimulationAssumptions withFixedIncomeReturnRate(BigDecimal value) {
    return toBuilder().fixedIncomeReturnRate(value).build();
  }

  public SimulationAssumptions withAnnualPension(BigDecimal value) {
    return toBuilder().annualPension(value).build();
  }

  public SimulationAssumptions withAnnualEmploymentIncome(BigDecimal value) {
    return toBuilder().annualEmploymentIncome(value).build();
  }

  public SimulationAssumptions withAnnualPreRetirementContribution(BigDecimal value) {
    return toBuilder().annualPreRetirementContribution(value).build();
  }

  public SimulationAssumptions withRetirementAge(int value) {
    return toBuilder().retirementAge(value).build();
  }

  public SimulationAssumptions withPensionStartAge(int value) {
    return toBuilder().pensionStartAge(value).build();
  }

  /** Rebase the temporal boundary without changing economic assumptions. */
  public SimulationAssumptions rebasedTo(
      int rebasedCurrentAge, int rebasedStartYear, List<SimulationEvent> remainingEvents) {
    int elapsedRetiredYears = Math.max(0, rebasedCurrentAge - Math.max(currentAge, retirementAge));
    BigDecimal accumulatedSpendingFactor =
        BigDecimal.ONE.add(effectiveSpendingGrowthRate()).pow(elapsedRetiredYears);
    return toBuilder()
        .currentAge(rebasedCurrentAge)
        .annualLivingExpenses(annualLivingExpenses.multiply(accumulatedSpendingFactor))
        .startYear(rebasedStartYear)
        .annualDiscretionaryExpenses(
            annualDiscretionaryExpenses.multiply(accumulatedSpendingFactor))
        .futureEvents(remainingEvents)
        .expenseProfile(expenseProfile.rebasedAt(rebasedStartYear - startYear))
        .build();
  }

  public SimulationAssumptions withExpenseProfile(ExpenseProfile value) {
    return toBuilder().expenseProfile(value).build();
  }

  /** Calendar context for an expense stage. The persisted stage offset starts at plan start. */
  public int expenseProfileStageYear(ExpenseProfileStep stage) {
    return planStartYear() + stage.fromYear();
  }

  public int expenseProfileStageAge(ExpenseProfileStep stage) {
    return ageAtPlanStart() + stage.fromYear();
  }

  public BigDecimal expenseProfileFactorForCalendarYear(int calendarYear) {
    return expenseProfile.factorForYear(calendarYear - planStartYear());
  }

  public static final class Builder {
    private int currentAge;
    private int endAge;
    private BigDecimal annualLivingExpenses;
    private BigDecimal inflationRate;
    private BigDecimal fixedIncomeReturnRate;
    private BigDecimal equityReturnRate;
    private Integer pensionStartAge;
    private BigDecimal annualPension;
    private BigDecimal capitalGainTaxRate;
    private int startYear;
    private BigDecimal annualDiscretionaryExpenses;
    private List<SimulationEvent> futureEvents;
    private BigDecimal rentalIncomeGrowthSpread;
    private BigDecimal spendingGrowthSpread;
    private RetirementFundingPolicy fundingPolicy;
    private int retirementAge;
    private BigDecimal annualEmploymentIncome;
    private BigDecimal annualPreRetirementContribution;
    private ExpenseProfile expenseProfile;
    private Map<Integer, AnnualSpendingBudget> calendarBudgets;

    private Builder(SimulationAssumptions source) {
      currentAge = source.currentAge;
      endAge = source.endAge;
      annualLivingExpenses = source.annualLivingExpenses;
      inflationRate = source.inflationRate;
      fixedIncomeReturnRate = source.fixedIncomeReturnRate;
      equityReturnRate = source.equityReturnRate;
      pensionStartAge = source.pensionStartAge;
      annualPension = source.annualPension;
      capitalGainTaxRate = source.capitalGainTaxRate;
      startYear = source.startYear;
      annualDiscretionaryExpenses = source.annualDiscretionaryExpenses;
      futureEvents = source.futureEvents;
      rentalIncomeGrowthSpread = source.rentalIncomeGrowthSpread;
      spendingGrowthSpread = source.spendingGrowthSpread;
      fundingPolicy = source.fundingPolicy;
      retirementAge = source.retirementAge;
      annualEmploymentIncome = source.annualEmploymentIncome;
      annualPreRetirementContribution = source.annualPreRetirementContribution;
      expenseProfile = source.expenseProfile;
      calendarBudgets = source.calendarBudgets;
    }

    public Builder currentAge(int value) {
      currentAge = value;
      return this;
    }

    public Builder endAge(int value) {
      endAge = value;
      return this;
    }

    public Builder annualLivingExpenses(BigDecimal value) {
      annualLivingExpenses = value;
      return this;
    }

    public Builder inflationRate(BigDecimal value) {
      inflationRate = value;
      return this;
    }

    public Builder fixedIncomeReturnRate(BigDecimal value) {
      fixedIncomeReturnRate = value;
      return this;
    }

    public Builder equityReturnRate(BigDecimal value) {
      equityReturnRate = value;
      return this;
    }

    public Builder pensionStartAge(Integer value) {
      pensionStartAge = value;
      return this;
    }

    public Builder annualPension(BigDecimal value) {
      annualPension = value;
      return this;
    }

    public Builder capitalGainTaxRate(BigDecimal value) {
      capitalGainTaxRate = value;
      return this;
    }

    public Builder startYear(int value) {
      startYear = value;
      return this;
    }

    public Builder annualDiscretionaryExpenses(BigDecimal value) {
      annualDiscretionaryExpenses = value;
      return this;
    }

    /** Adjust total recurring spending while preserving the living/discretionary proportion. */
    public Builder recurringSpending(BigDecimal value) {
      if (value == null || value.signum() < 0)
        throw new IllegalArgumentException("Recurring spending cannot be negative");
      BigDecimal current = annualLivingExpenses.add(annualDiscretionaryExpenses);
      BigDecimal living =
          current.signum() == 0
              ? value
              : value
                  .multiply(annualLivingExpenses)
                  .divide(current, 12, java.math.RoundingMode.HALF_UP);
      annualLivingExpenses = living;
      annualDiscretionaryExpenses = value.subtract(living);
      return this;
    }

    public Builder futureEvents(List<SimulationEvent> value) {
      futureEvents = value;
      return this;
    }

    public Builder rentalIncomeGrowthSpread(BigDecimal value) {
      rentalIncomeGrowthSpread = value;
      return this;
    }

    public Builder spendingGrowthSpread(BigDecimal value) {
      spendingGrowthSpread = value;
      return this;
    }

    public Builder fundingStrategy(SimulationFundingStrategy value) {
      fundingPolicy =
          new RetirementFundingPolicy(
              value,
              fundingPolicy.reserveTargetYears(),
              fundingPolicy.equityHarvestThresholdRate(),
              fundingPolicy.equityHarvestShare(),
              fundingPolicy.allowEmergencyEquityWithdrawal(),
              fundingPolicy.fundingOrder());
      return this;
    }

    public Builder safeReserveYears(BigDecimal value) {
      fundingPolicy =
          new RetirementFundingPolicy(
              fundingPolicy.fundingStrategy(),
              value,
              fundingPolicy.equityHarvestThresholdRate(),
              fundingPolicy.equityHarvestShare(),
              fundingPolicy.allowEmergencyEquityWithdrawal(),
              fundingPolicy.fundingOrder());
      return this;
    }

    public Builder equityHarvestMinimumReturnRate(BigDecimal value) {
      fundingPolicy =
          new RetirementFundingPolicy(
              fundingPolicy.fundingStrategy(),
              fundingPolicy.reserveTargetYears(),
              value,
              fundingPolicy.equityHarvestShare(),
              fundingPolicy.allowEmergencyEquityWithdrawal(),
              fundingPolicy.fundingOrder());
      return this;
    }

    public Builder equityGainHarvestRate(BigDecimal value) {
      fundingPolicy =
          new RetirementFundingPolicy(
              fundingPolicy.fundingStrategy(),
              fundingPolicy.reserveTargetYears(),
              fundingPolicy.equityHarvestThresholdRate(),
              value,
              fundingPolicy.allowEmergencyEquityWithdrawal(),
              fundingPolicy.fundingOrder());
      return this;
    }

    public Builder allowEmergencyEquityWithdrawal(boolean value) {
      fundingPolicy =
          new RetirementFundingPolicy(
              fundingPolicy.fundingStrategy(),
              fundingPolicy.reserveTargetYears(),
              fundingPolicy.equityHarvestThresholdRate(),
              fundingPolicy.equityHarvestShare(),
              value,
              fundingPolicy.fundingOrder());
      return this;
    }

    public Builder retirementAge(int value) {
      retirementAge = value;
      return this;
    }

    public Builder annualEmploymentIncome(BigDecimal value) {
      annualEmploymentIncome = value;
      return this;
    }

    public Builder annualPreRetirementContribution(BigDecimal value) {
      annualPreRetirementContribution = value;
      return this;
    }

    public Builder fundingOrder(List<RetirementFundingSource> value) {
      fundingPolicy =
          new RetirementFundingPolicy(
              fundingPolicy.fundingStrategy(),
              fundingPolicy.reserveTargetYears(),
              fundingPolicy.equityHarvestThresholdRate(),
              fundingPolicy.equityHarvestShare(),
              fundingPolicy.allowEmergencyEquityWithdrawal(),
              value);
      return this;
    }

    public Builder fundingPolicy(RetirementFundingPolicy value) {
      fundingPolicy = Objects.requireNonNull(value, "fundingPolicy");
      return this;
    }

    public Builder expenseProfile(ExpenseProfile value) {
      expenseProfile = value;
      return this;
    }

    public Builder calendarBudgets(Map<Integer, AnnualSpendingBudget> value) {
      calendarBudgets = value;
      return this;
    }

    public SimulationAssumptions build() {
      return new SimulationAssumptions(
          currentAge,
          endAge,
          annualLivingExpenses,
          inflationRate,
          fixedIncomeReturnRate,
          equityReturnRate,
          pensionStartAge,
          annualPension,
          capitalGainTaxRate,
          startYear,
          annualDiscretionaryExpenses,
          futureEvents,
          rentalIncomeGrowthSpread,
          spendingGrowthSpread,
          fundingPolicy,
          retirementAge,
          annualEmploymentIncome,
          annualPreRetirementContribution,
          expenseProfile,
          calendarBudgets);
    }
  }
}
