package com.smartbox.investory.retirement.simulation;

import com.smartbox.investory.profile.api.model.EconomicBucket;
import com.smartbox.investory.profile.api.model.InvestmentProfile;
import com.smartbox.investory.retirement.api.model.*;
import com.smartbox.investory.retirement.api.model.FrozenBondCashFlowProjection;
import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Canonical retirement orchestrator. Asset mechanics remain behind public module APIs. */
@Service
public class RetirementSimulationService implements RetirementSimulation {
  private static final BigDecimal ZERO = BigDecimal.ZERO;
  private static final BigDecimal CONSERVATIVE_REAL_ESTATE_SALE_FRACTION = new BigDecimal("0.20");
  private final FrozenBondCashFlowProjection bondCashFlows;

  public RetirementSimulationService() {
    this(new FrozenBondCashFlowProjection());
  }

  public RetirementSimulationService(FrozenBondCashFlowProjection bondCashFlows) {
    this.bondCashFlows = bondCashFlows;
  }

  @Override
  public SimulationResult simulate(
      InvestmentProfile profile, SimulationAssumptions assumptions, SimulationScenario scenario) {
    return simulate(profile, assumptions, scenario, assumptions.startYear());
  }

  @Override
  public SimulationResult simulate(
      InvestmentProfile profile,
      SimulationAssumptions assumptions,
      SimulationScenario scenario,
      int baselineYear) {
    return simulateInternal(profile, assumptions, scenario, baselineYear, BigDecimal.ONE, false);
  }

  @Override
  public SimulationYear simulateRemainingYear(
      InvestmentProfile profile,
      SimulationAssumptions assumptions,
      SimulationScenario scenario,
      int baselineYear,
      BigDecimal recurringFraction) {
    if (recurringFraction == null
        || recurringFraction.signum() < 0
        || recurringFraction.compareTo(BigDecimal.ONE) > 0) {
      throw new IllegalArgumentException("Recurring fraction must be between 0 and 1");
    }
    return simulateInternal(profile, assumptions, scenario, baselineYear, recurringFraction, true)
        .years()
        .getFirst();
  }

  private SimulationResult simulateInternal(
      InvestmentProfile profile,
      SimulationAssumptions assumptions,
      SimulationScenario scenario,
      int baselineYear,
      BigDecimal firstYearRecurringFraction,
      boolean firstYearOnly) {

    ScenarioEffectiveAssumptions effective =
        ScenarioEffectiveAssumptions.forScenario(profile, assumptions, scenario, baselineYear);
    PlanningBuckets buckets =
        (firstYearOnly
            ? PlanningBuckets.fromLiveProfileWithBondYield(
                profile, effective.equityReturnRate(), effective.capitalBondReturnRate())
            : PlanningBuckets.fromReviewedProfileWithBondYield(
                profile, effective.equityReturnRate(), effective.capitalBondReturnRate()));
    var engine = new RetirementBucketEngine();
    var years = new java.util.ArrayList<SimulationYear>();
    Integer failureAge = null;
    BigDecimal firstShortfall = ZERO, totalUnfunded = ZERO;
    BigDecimal livingSpending = assumptions.annualLivingExpenses();
    BigDecimal extrasSpending = assumptions.annualDiscretionaryExpenses();
    // Profile rental income is the frozen baseline for the explicit baseline year supplied by
    // the forward context. The simulator itself does not resolve calendar time.
    int yearsFromBaseline = Math.max(0, assumptions.startYear() - baselineYear);
    BigDecimal rentalBaseline = buckets.rentalCashIncome();
    BigDecimal rental =
        rentalBaseline.multiply(
            BigDecimal.ONE.add(effective.rentalIncomeGrowthRate()).pow(yearsFromBaseline));
    Map<Integer, BigDecimal> eventIncomeByYear =
        eventTotals(assumptions, SimulationEventType.ONE_OFF_INCOME);
    Map<Integer, BigDecimal> eventExpenseByYear =
        eventTotals(assumptions, SimulationEventType.ONE_OFF_EXPENSE);
    PlanningBuckets current = buckets;
    boolean apartmentSold = false;
    var bondLedger =
        BondReinvestmentLedger.needed(profile) ? new BondReinvestmentLedger(profile) : null;
    for (int age = assumptions.currentAge(); age <= assumptions.endAge(); age++) {
      int year = assumptions.startYear() + age - assumptions.currentAge();
      BigDecimal recurringFraction =
          age == assumptions.currentAge() ? firstYearRecurringFraction : BigDecimal.ONE;
      boolean retired = age >= assumptions.retirementAge();
      var budget = assumptions.calendarBudgets().get(year);
      BigDecimal expenseFactor = assumptions.expenseProfileFactorForCalendarYear(year);
      BigDecimal living =
          budget != null && budget.recurring() != null
              ? budget.recurring()
              : livingSpending.multiply(expenseFactor);
      BigDecimal extras =
          budget != null && budget.extras() != null
              ? budget.extras()
              : extrasSpending.multiply(expenseFactor);
      BigDecimal costs = retired ? living.add(extras).multiply(recurringFraction) : ZERO;
      BigDecimal employment =
          retired ? ZERO : assumptions.annualEmploymentIncome().multiply(recurringFraction);
      BigDecimal pension =
          assumptions.pensionStartsAtOrBefore(age)
              ? assumptions.annualPension().multiply(recurringFraction)
              : ZERO;
      BigDecimal eventIncome = eventIncomeByYear.getOrDefault(year, ZERO);
      BigDecimal eventExpense = eventExpenseByYear.getOrDefault(year, ZERO);
      BigDecimal periodRental = rental.multiply(recurringFraction);
      BigDecimal bondIncome =
          (bondLedger == null
                  ? bondCashFlows.cashIncome(profile, assumptions, year)
                  : bondLedger.cashIncome(year))
              .multiply(recurringFraction);
      BigDecimal cashIncome =
          recurringIncome(employment, pension, eventIncome, periodRental, bondIncome);
      BigDecimal reliableRecurringIncome =
          recurringIncome(employment, pension, ZERO, periodRental, bondIncome);
      BigDecimal annualBondReturn = effective.capitalBondReturnRate().multiply(recurringFraction);
      BigDecimal annualEquityReturn = effective.equityReturnRate().multiply(recurringFraction);
      PlanningBuckets annualBuckets = annualBuckets(current, annualBondReturn, annualEquityReturn);
      boolean sellApartment = scenario == SimulationScenario.CONSERVATIVE && !apartmentSold;
      var result =
          engine.simulate(
              annualBuckets,
              costs.add(eventExpense),
              cashIncome,
              assumptions.fundingPolicy(),
              annualBondReturn,
              annualEquityReturn,
              safeReserveTargetAmount(assumptions.fundingPolicy(), costs, reliableRecurringIncome),
              sellApartment ? CONSERVATIVE_REAL_ESTATE_SALE_FRACTION : ZERO,
              RetirementBucketEngine.DEFAULT_REAL_ESTATE_BOND_REINVESTMENT_SHARE,
              RetirementBucketEngine.DEFAULT_REAL_ESTATE_EQUITY_REINVESTMENT_SHARE);
      apartmentSold = apartmentSold || result.realEstateSaleProceeds().signum() > 0;
      BigDecimal safeReserveTarget = result.safeReserveTargetAmount();
      var c = result.buckets().get(EconomicBucket.LIQUID_CASH);
      var b = result.buckets().get(EconomicBucket.FIXED_INCOME);
      if (bondLedger != null) {
        var transfer =
            bondLedger.closeYear(
                year,
                b.startValue().add(b.returnAmount()),
                b.withdrawal(),
                b.expectedEndValue(),
                c.expectedEndValue());
        b =
            new BucketResult(
                b.bucket(),
                b.startValue(),
                b.returnAmount(),
                b.refill().add(transfer.bonds().subtract(b.expectedEndValue())),
                b.withdrawal(),
                transfer.bonds());
        c =
            new BucketResult(
                c.bucket(),
                c.startValue(),
                c.returnAmount(),
                c.refill().add(transfer.cash().subtract(c.expectedEndValue())),
                c.withdrawal(),
                transfer.cash());
      }
      var rawEquities = result.buckets().get(EconomicBucket.EQUITY);
      // Contributions are an input cash flow before the next year, not a source-domain holding.
      BigDecimal contribution =
          retired
              ? ZERO
              : assumptions.annualPreRetirementContribution().multiply(recurringFraction);
      var e = withContribution(rawEquities, retired, contribution);
      var re = result.buckets().get(EconomicBucket.REAL_ESTATE);
      if (result.unfunded().signum() > 0 && failureAge == null) {
        failureAge = age;
        firstShortfall = result.unfunded();
      }
      totalUnfunded = totalUnfunded.add(result.unfunded());
      years.add(
          SimulationYear.bucket(
              age,
              year,
              retired,
              costs,
              eventExpense,
              employment,
              pension,
              eventIncome,
              periodRental,
              cashIncome,
              bondIncome,
              c,
              b,
              e,
              re,
              result.unfunded(),
              contribution,
              safeReserveTarget));
      BigDecimal nextEquities = e.expectedEndValue();
      current = nextBuckets(current, c, b, nextEquities, re, rental);
      rental = rental.multiply(BigDecimal.ONE.add(effective.rentalIncomeGrowthRate()));
      if (result.realEstateSaleProceeds().signum() > 0)
        rental = rental.multiply(new BigDecimal("0.80"));
      if (retired) {
        BigDecimal growth = BigDecimal.ONE.add(effective.spendingGrowthRate());
        livingSpending = livingSpending.multiply(growth);
        extrasSpending = extrasSpending.multiply(growth);
      }
      if (firstYearOnly) break;
    }
    return new SimulationResult(
        scenario, failureAge != null, failureAge, firstShortfall, totalUnfunded, years);
  }

  @Override
  public Map<SimulationScenario, SimulationResult> compareScenarios(
      InvestmentProfile profile, SimulationAssumptions assumptions) {
    return compareScenarios(profile, assumptions, assumptions.startYear());
  }

  @Override
  public Map<SimulationScenario, SimulationResult> compareScenarios(
      InvestmentProfile profile, SimulationAssumptions assumptions, int baselineYear) {
    EnumMap<SimulationScenario, SimulationResult> results = new EnumMap<>(SimulationScenario.class);
    for (SimulationScenario scenario : SimulationScenario.values())
      results.put(
          scenario,
          simulateInternal(profile, assumptions, scenario, baselineYear, BigDecimal.ONE, false));
    return results;
  }

  private static Map<Integer, BigDecimal> eventTotals(
      SimulationAssumptions assumptions, SimulationEventType type) {
    return assumptions.futureEvents().stream()
        .filter(event -> event.type() == type)
        .collect(
            java.util.stream.Collectors.toUnmodifiableMap(
                SimulationEvent::year, SimulationEvent::amount, BigDecimal::add));
  }

  private static BigDecimal recurringIncome(
      BigDecimal employment,
      BigDecimal pension,
      BigDecimal eventIncome,
      BigDecimal periodRental,
      BigDecimal bondIncome) {
    return employment.add(pension).add(eventIncome).add(periodRental).add(bondIncome);
  }

  private static BigDecimal safeReserveTargetAmount(
      RetirementFundingPolicy policy, BigDecimal spending, BigDecimal reliableRecurringIncome) {
    BigDecimal fundingNeed = spending.subtract(reliableRecurringIncome).max(ZERO);
    return policy.reserveTargetYears().multiply(fundingNeed);
  }

  private static PlanningBuckets annualBuckets(
      PlanningBuckets current, BigDecimal bondReturn, BigDecimal equityReturn) {
    return new PlanningBuckets(
        current.cash(),
        new PlanningBucket(
            EconomicBucket.FIXED_INCOME,
            current.bonds().startValue(),
            bondReturn,
            current.bonds().spendingPriority(),
            current.bonds().targetValue(),
            RefillPolicy.NONE),
        new PlanningBucket(
            EconomicBucket.EQUITY,
            current.equities().startValue(),
            equityReturn,
            current.equities().spendingPriority(),
            current.equities().targetValue(),
            RefillPolicy.EQUITY_HARVEST),
        current.realEstate(),
        current.rentalCashIncome(),
        current.realEstateGrowthRate());
  }

  private static BucketResult withContribution(
      BucketResult equities, boolean retired, BigDecimal contribution) {
    if (retired || contribution.signum() == 0) return equities;
    return new BucketResult(
        EconomicBucket.EQUITY,
        equities.startValue(),
        equities.returnAmount(),
        equities.refill(),
        equities.withdrawal(),
        equities.expectedEndValue().add(contribution));
  }

  private static PlanningBuckets nextBuckets(
      PlanningBuckets current,
      BucketResult cash,
      BucketResult bonds,
      BigDecimal equities,
      BucketResult realEstate,
      BigDecimal rental) {
    return new PlanningBuckets(
        new PlanningBucket(
            EconomicBucket.LIQUID_CASH, cash.expectedEndValue(), ZERO, 1, ZERO, RefillPolicy.NONE),
        new PlanningBucket(
            EconomicBucket.FIXED_INCOME,
            bonds.expectedEndValue(),
            current.bonds().plannedYieldRate(),
            2,
            current.bonds().targetValue(),
            RefillPolicy.NONE),
        new PlanningBucket(
            EconomicBucket.EQUITY,
            equities,
            current.equities().plannedYieldRate(),
            3,
            ZERO,
            RefillPolicy.EQUITY_HARVEST),
        new PlanningBucket(
            EconomicBucket.REAL_ESTATE,
            realEstate.expectedEndValue(),
            ZERO,
            4,
            ZERO,
            RefillPolicy.NONE),
        rental,
        current.realEstateGrowthRate());
  }
}
