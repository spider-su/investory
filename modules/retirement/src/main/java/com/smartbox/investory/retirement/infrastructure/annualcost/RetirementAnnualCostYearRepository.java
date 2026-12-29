package com.smartbox.investory.retirement.infrastructure.annualcost;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface RetirementAnnualCostYearRepository
    extends JpaRepository<RetirementAnnualCostYearEntity, Long> {
  Optional<RetirementAnnualCostYearEntity> findByPlanIdAndYear(Long planId, int year);

  List<RetirementAnnualCostYearEntity> findAllByPlanIdAndYearLessThanOrderByYearDesc(
      Long planId, int year);

  @Query(
      value =
          """
          SELECT y.year, y.annual_extras AS "extras",
                 CASE WHEN y.category_budget THEN
                   COALESCE((SELECT SUM(g.monthly_amount) * 12
                             FROM investory.retirement_annual_cost_groups g
                             WHERE g.year_id = y.id), 0)
                 END AS "recurring"
          FROM investory.retirement_annual_cost_years y
          WHERE y.portfolio_id = :portfolioId AND y.plan_id = :planId
            AND (y.category_budget OR y.annual_extras IS NOT NULL)
          """,
      nativeQuery = true)
  List<CalendarBudgetRow> findCalendarBudgets(Long portfolioId, Long planId);

  interface CalendarBudgetRow {
    int getYear();

    BigDecimal getRecurring();

    BigDecimal getExtras();
  }
}
