package com.smartbox.investory.retirement.infrastructure.annualcost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.YearBudget;
import com.smartbox.investory.retirement.infrastructure.plan.RetirementPlanEntity;
import com.smartbox.investory.retirement.infrastructure.plan.RetirementPlanRepository;
import com.smartbox.investory.retirement.infrastructure.planningyear.RetirementPlanningYearRepository;
import com.smartbox.investory.retirement.infrastructure.planningyear.RetirementPlanningYearStateCodec;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RetirementAnnualCostsServiceTest {
  private final RetirementPlanRepository plans = mock(RetirementPlanRepository.class);
  private final RetirementAnnualCostGroupRepository groups =
      mock(RetirementAnnualCostGroupRepository.class);
  private final RetirementAnnualCostYearRepository years =
      mock(RetirementAnnualCostYearRepository.class);
  private final RetirementAnnualCostsService costs =
      new RetirementAnnualCostsService(
          plans,
          groups,
          years,
          mock(RetirementPlanningYearRepository.class),
          mock(RetirementPlanningYearStateCodec.class),
          Clock.systemUTC());

  @Test
  void editingExtrasDoesNotChangeAnotherYearOfTheSamePlan() {
    var plan = new RetirementPlanEntity();
    plan.setId(4L);
    plan.setPortfolioId(2L);
    plan.setAnnualLivingExpenses(new BigDecimal("1200"));
    plan.setAnnualDiscretionaryExpenses(new BigDecimal("400"));
    when(plans.findByIdAndPortfolioId(4L, 2L)).thenReturn(Optional.of(plan));
    year(2026, 10L);
    year(2027, 11L);

    assertThat(costs.saveAnnualExtras(2L, 4L, 2027, new BigDecimal("500")).annualExtras())
        .isEqualByComparingTo("500");
    assertThat(costs.load(2L, 4L, 2026).annualExtras()).isEqualByComparingTo("400");
  }

  @Test
  void explicitCategoryBudgetDrivesTheHeadlineOnlyForTheSelectedYear() {
    var plan = new RetirementPlanEntity();
    plan.setId(4L);
    plan.setPortfolioId(2L);
    plan.setAnnualLivingExpenses(new BigDecimal("1200"));
    plan.setAnnualDiscretionaryExpenses(new BigDecimal("400"));
    when(plans.findByIdAndPortfolioId(4L, 2L)).thenReturn(Optional.of(plan));
    year(2026, 10L);
    year(2027, 11L);
    when(groups.findCategoryName(2L, 84L)).thenReturn(Optional.of("Synthetic budget"));
    var group = mock(RetirementAnnualCostGroupRepository.GroupRow.class);
    when(group.getCategoryId()).thenReturn(84L);
    when(group.getMonthlyAmount()).thenReturn(new BigDecimal("70"));
    when(groups.findGroupsWithCategories(11L)).thenReturn(List.of(group));

    var updated =
        costs.saveYearBudget(
            2L, 4L, 2027, new YearBudget(Map.of(84L, new BigDecimal("70")), new BigDecimal("500")));

    assertThat(updated.monthlyLivingCosts()).isEqualByComparingTo("70");
    assertThat(updated.annualLivingCosts()).isEqualByComparingTo("840");
    assertThat(updated.otherMonthlyCosts()).isZero();
    assertThat(costs.load(2L, 4L, 2026).annualLivingCosts()).isEqualByComparingTo("1200");
    assertThat(plan.getAnnualDiscretionaryExpenses()).isEqualByComparingTo("400");
  }

  private void year(int year, long id) {
    var row = new RetirementAnnualCostYearEntity();
    row.setId(id);
    row.setYear(year);
    when(years.findByPlanIdAndYear(4L, year)).thenReturn(Optional.of(row));
  }
}
