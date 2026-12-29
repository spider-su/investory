package com.smartbox.investory.retirement.infrastructure.annualcost;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface RetirementAnnualCostGroupRepository
    extends JpaRepository<RetirementAnnualCostGroupEntity, Long> {
  List<RetirementAnnualCostGroupEntity> findAllByYearIdOrderBySortOrderAscIdAsc(Long yearId);

  Optional<RetirementAnnualCostGroupEntity> findByIdAndYearId(Long id, Long yearId);

  boolean existsByYearIdAndNameIgnoreCaseAndIdNot(Long yearId, String name, Long id);

  boolean existsByYearIdAndNameIgnoreCase(Long yearId, String name);

  boolean existsByYearIdAndCategoryId(Long yearId, Long categoryId);

  @Query(
      value = "SELECT investory.ensure_spending_category(:portfolioId, :name)",
      nativeQuery = true)
  Long ensureSpendingCategory(Long portfolioId, String name);

  @Query(
      value =
          """
          SELECT name FROM investory.spending_category
          WHERE portfolio_id = :portfolioId AND id = :categoryId
          """,
      nativeQuery = true)
  Optional<String> findCategoryName(Long portfolioId, Long categoryId);

  @Query(
      value =
          """
      SELECT g.id, g.name, g.monthly_amount AS "monthlyAmount", g.sort_order AS "sortOrder",
             g.category_id AS "categoryId", c.name AS "categoryName"
      FROM investory.retirement_annual_cost_groups g
      JOIN investory.spending_category c ON c.portfolio_id = g.portfolio_id AND c.id = g.category_id
      WHERE g.year_id = :yearId ORDER BY g.sort_order, g.id
      """,
      nativeQuery = true)
  List<GroupRow> findGroupsWithCategories(Long yearId);

  int countByYearId(Long yearId);

  interface GroupRow {
    Long getId();

    String getName();

    BigDecimal getMonthlyAmount();

    int getSortOrder();

    Long getCategoryId();

    String getCategoryName();
  }
}
