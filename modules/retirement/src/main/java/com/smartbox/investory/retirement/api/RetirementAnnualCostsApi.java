package com.smartbox.investory.retirement.api;

import com.smartbox.investory.retirement.api.model.AnnualCostSchedule;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Editable annual-cost breakdown owned by a saved retirement plan. */
public interface RetirementAnnualCostsApi {
  AnnualCosts load(Long portfolioId, Long planId, int year);

  /** Returns the saved budget without creating or copying an annual-cost year. */
  Optional<SpendingBudget> findSpendingBudget(Long portfolioId, Long planId, int year);

  AnnualCosts saveGroup(
      Long portfolioId, Long planId, int year, Long groupId, String name, BigDecimal monthlyAmount);

  AnnualCosts deleteGroup(Long portfolioId, Long planId, int year, Long groupId);

  AnnualCosts saveAnnualExtras(Long portfolioId, Long planId, int year, BigDecimal annualAmount);

  /** Replaces the recurring breakdown using existing portfolio categories, for one plan year. */
  AnnualCosts saveYearBudget(Long portfolioId, Long planId, int year, YearBudget budget);

  AnnualCostSchedule saveSchedule(
      Long portfolioId, Long planId, int year, AnnualCostSchedule schedule);

  record YearBudget(Map<Long, BigDecimal> monthlyByCategory, BigDecimal annualExtras) {}

  record AnnualCosts(
      Long planId,
      int year,
      String planName,
      List<Group> groups,
      BigDecimal monthlyLivingCosts,
      BigDecimal annualLivingCosts,
      BigDecimal annualExtras,
      Integer approvedYear,
      BigDecimal approvedMonthlyLivingCosts,
      BigDecimal otherMonthlyCosts,
      AnnualCostSchedule commitmentSchedule) {
    public AnnualCosts {
      groups = groups == null ? List.of() : List.copyOf(groups);
    }

    public AnnualCosts(
        Long planId,
        int year,
        String planName,
        List<Group> groups,
        BigDecimal monthlyLivingCosts,
        BigDecimal annualLivingCosts,
        BigDecimal annualExtras,
        Integer approvedYear,
        BigDecimal approvedMonthlyLivingCosts,
        BigDecimal otherMonthlyCosts) {
      this(
          planId,
          year,
          planName,
          groups,
          monthlyLivingCosts,
          annualLivingCosts,
          annualExtras,
          approvedYear,
          approvedMonthlyLivingCosts,
          otherMonthlyCosts,
          AnnualCostSchedule.EMPTY);
    }
  }

  record Group(
      Long id,
      String name,
      BigDecimal monthlyAmount,
      int sortOrder,
      Long categoryId,
      String categoryName) {}

  record SpendingBudget(
      String planName,
      List<Group> groups,
      BigDecimal annualExtras,
      BigDecimal otherMonthlyCosts,
      AnnualCostSchedule commitmentSchedule) {
    public SpendingBudget(
        String planName,
        List<Group> groups,
        BigDecimal annualExtras,
        BigDecimal otherMonthlyCosts) {
      this(planName, groups, annualExtras, otherMonthlyCosts, AnnualCostSchedule.EMPTY);
    }
  }
}
