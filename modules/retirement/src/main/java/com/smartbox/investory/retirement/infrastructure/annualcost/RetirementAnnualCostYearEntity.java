package com.smartbox.investory.retirement.infrastructure.annualcost;

import com.smartbox.investory.retirement.api.model.AnnualCostSchedule;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(
    name = "retirement_annual_cost_years",
    uniqueConstraints =
        @UniqueConstraint(
            name = "uq_retirement_annual_cost_years_plan_year",
            columnNames = {"plan_id", "year"}))
@Getter
@Setter
public class RetirementAnnualCostYearEntity {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "plan_id", nullable = false)
  private Long planId;

  @Column(name = "portfolio_id", nullable = false)
  private Long portfolioId;

  @Column(name = "year", nullable = false)
  private int year;

  @Column(name = "category_budget", nullable = false)
  private boolean categoryBudget;

  @Column(name = "annual_extras")
  private BigDecimal annualExtras;

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "commitment_schedule", columnDefinition = "jsonb")
  private AnnualCostSchedule commitmentSchedule;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;
}
