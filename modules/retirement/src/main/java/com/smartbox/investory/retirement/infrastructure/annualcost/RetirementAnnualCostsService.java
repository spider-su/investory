package com.smartbox.investory.retirement.infrastructure.annualcost;

import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.retirement.api.RetirementPlanApi;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule;
import com.smartbox.investory.retirement.api.model.PlanningMetric;
import com.smartbox.investory.retirement.api.model.PlanningValueKind;
import com.smartbox.investory.retirement.api.model.PlanningYearStatus;
import com.smartbox.investory.retirement.infrastructure.plan.RetirementPlanEntity;
import com.smartbox.investory.retirement.infrastructure.plan.RetirementPlanRepository;
import com.smartbox.investory.retirement.infrastructure.planningyear.RetirementPlanningYearEntity;
import com.smartbox.investory.retirement.infrastructure.planningyear.RetirementPlanningYearRepository;
import com.smartbox.investory.retirement.infrastructure.planningyear.RetirementPlanningYearStateCodec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class RetirementAnnualCostsService implements RetirementAnnualCostsApi {
  private static final BigDecimal TWELVE = BigDecimal.valueOf(12);

  private final RetirementPlanRepository plans;
  private final RetirementAnnualCostGroupRepository groups;
  private final RetirementAnnualCostYearRepository costYears;
  private final RetirementPlanningYearRepository planningYears;
  private final RetirementPlanningYearStateCodec yearState;
  private final Clock clock;

  public RetirementAnnualCostsService(
      RetirementPlanRepository plans,
      RetirementAnnualCostGroupRepository groups,
      RetirementAnnualCostYearRepository costYears,
      RetirementPlanningYearRepository planningYears,
      RetirementPlanningYearStateCodec yearState,
      Clock clock) {
    this.plans = plans;
    this.groups = groups;
    this.costYears = costYears;
    this.planningYears = planningYears;
    this.yearState = yearState;
    this.clock = clock;
  }

  @Override
  public AnnualCosts load(Long portfolioId, Long planId, int year) {
    RetirementPlanEntity plan = getPlan(portfolioId, planId);
    return annualCosts(plan, ensureCostYear(plan, year));
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<SpendingBudget> findSpendingBudget(Long portfolioId, Long planId, int year) {
    RetirementPlanEntity plan = getPlan(portfolioId, planId);
    return costYears
        .findByPlanIdAndYear(planId, year)
        .map(
            saved -> {
              var costs = annualCosts(plan, saved);
              return new SpendingBudget(
                  costs.planName(),
                  costs.groups(),
                  costs.annualExtras(),
                  costs.otherMonthlyCosts(),
                  costs.commitmentSchedule());
            });
  }

  @Override
  public AnnualCosts saveGroup(
      Long portfolioId,
      Long planId,
      int year,
      Long groupId,
      String name,
      BigDecimal monthlyAmount) {
    RetirementPlanEntity plan = getPlan(portfolioId, planId);
    RetirementAnnualCostYearEntity costYear = ensureCostYear(plan, year);
    String normalizedName = normalizeName(name);
    requireNonNegative(monthlyAmount, "Monthly amount");
    boolean duplicate =
        groupId == null
            ? groups.existsByYearIdAndNameIgnoreCase(costYear.getId(), normalizedName)
            : groups.existsByYearIdAndNameIgnoreCaseAndIdNot(
                costYear.getId(), normalizedName, groupId);
    if (duplicate) throw new IllegalArgumentException("A cost group with this name already exists");

    RetirementAnnualCostGroupEntity group =
        groupId == null
            ? new RetirementAnnualCostGroupEntity()
            : groups
                .findByIdAndYearId(groupId, costYear.getId())
                .orElseThrow(RetirementPlanApi.PlanNotFoundException::new);
    group.setYearId(costYear.getId());
    if (groupId == null) {
      Long categoryId = groups.ensureSpendingCategory(portfolioId, normalizedName);
      if (groups.existsByYearIdAndCategoryId(costYear.getId(), categoryId)) {
        throw new IllegalArgumentException("This spending category already has a cost group");
      }
      group.setPortfolioId(portfolioId);
      group.setCategoryId(categoryId);
    }
    group.setName(normalizedName);
    group.setMonthlyAmount(monthlyAmount);
    Instant now = Instant.now(clock);
    if (group.getCreatedAt() == null) group.setCreatedAt(now);
    group.setUpdatedAt(now);
    if (groupId == null) group.setSortOrder(groups.countByYearId(costYear.getId()));
    groups.save(group);
    touchPlan(plan);
    return annualCosts(plan, costYear);
  }

  @Override
  public AnnualCosts deleteGroup(Long portfolioId, Long planId, int year, Long groupId) {
    RetirementPlanEntity plan = getPlan(portfolioId, planId);
    RetirementAnnualCostYearEntity costYear = ensureCostYear(plan, year);
    RetirementAnnualCostGroupEntity group =
        groups
            .findByIdAndYearId(groupId, costYear.getId())
            .orElseThrow(RetirementPlanApi.PlanNotFoundException::new);
    if (schedule(costYear).commitments().stream()
        .anyMatch(commitment -> Objects.equals(commitment.categoryId(), group.getCategoryId())))
      throw new IllegalArgumentException(
          "Remove scheduled commitments before deleting the category");
    groups.delete(group);
    touchPlan(plan);
    return annualCosts(plan, costYear);
  }

  @Override
  public AnnualCosts saveAnnualExtras(
      Long portfolioId, Long planId, int year, BigDecimal annualAmount) {
    requireNonNegative(annualAmount, "Annual cost");
    RetirementPlanEntity plan = getPlan(portfolioId, planId);
    RetirementAnnualCostYearEntity costYear = ensureCostYear(plan, year);
    costYear.setAnnualExtras(annualAmount);
    return annualCosts(plan, costYear);
  }

  @Override
  public AnnualCosts saveYearBudget(Long portfolioId, Long planId, int year, YearBudget budget) {
    if (budget == null
        || budget.monthlyByCategory() == null
        || budget.monthlyByCategory().isEmpty())
      throw new IllegalArgumentException("At least one spending category is required");
    requireNonNegative(budget.annualExtras(), "Annual extras");
    budget
        .monthlyByCategory()
        .forEach(
            (categoryId, amount) -> {
              if (categoryId == null || categoryId <= 0)
                throw new IllegalArgumentException("An existing spending category is required");
              requireNonNegative(amount, "Monthly amount");
              if (amount.stripTrailingZeros().scale() > 2
                  || (long) amount.precision() - amount.scale() > 17)
                throw new IllegalArgumentException("Monthly amount is outside supported precision");
            });
    RetirementPlanEntity plan = getPlan(portfolioId, planId);
    var categoryNames =
        budget.monthlyByCategory().keySet().stream()
            .collect(
                Collectors.toMap(
                    Function.identity(),
                    categoryId ->
                        groups
                            .findCategoryName(portfolioId, categoryId)
                            .orElseThrow(
                                () -> new IllegalArgumentException("Unknown spending category"))));
    RetirementAnnualCostYearEntity costYear = ensureCostYear(plan, year);
    var existing =
        groups.findAllByYearIdOrderBySortOrderAscIdAsc(costYear.getId()).stream()
            .collect(
                Collectors.toMap(
                    RetirementAnnualCostGroupEntity::getCategoryId, Function.identity()));
    if (!budget.monthlyByCategory().keySet().containsAll(existing.keySet()))
      throw new IllegalArgumentException(
          "Include all existing budget categories; use zero to disable one");

    int sortOrder =
        existing.values().stream()
                .mapToInt(RetirementAnnualCostGroupEntity::getSortOrder)
                .max()
                .orElse(-1)
            + 1;
    Instant now = Instant.now(clock);
    for (Long categoryId : categoryNames.keySet().stream().sorted().toList()) {
      BigDecimal amount = budget.monthlyByCategory().get(categoryId);
      RetirementAnnualCostGroupEntity row = existing.get(categoryId);
      if (row == null) {
        row = new RetirementAnnualCostGroupEntity();
        row.setYearId(costYear.getId());
        row.setPortfolioId(portfolioId);
        row.setCategoryId(categoryId);
        row.setName(categoryNames.get(categoryId));
        row.setCreatedAt(now);
        row.setSortOrder(sortOrder++);
      } else if (row.getMonthlyAmount().compareTo(amount) == 0) {
        continue;
      }
      row.setMonthlyAmount(amount);
      row.setUpdatedAt(now);
      groups.save(row);
    }
    costYear.setCategoryBudget(true);
    costYear.setAnnualExtras(budget.annualExtras());
    groups.flush();
    return annualCosts(plan, costYear);
  }

  @Override
  public AnnualCostSchedule saveSchedule(
      Long portfolioId, Long planId, int year, AnnualCostSchedule schedule) {
    if (schedule == null) throw new IllegalArgumentException("A commitment schedule is required");
    var costYear = ensureCostYear(getPlan(portfolioId, planId), year);
    var categoryIds =
        costGroups(costYear.getId()).stream().map(Group::categoryId).collect(Collectors.toSet());
    if (schedule.commitments().stream()
        .anyMatch(entry -> !categoryIds.contains(entry.categoryId())))
      throw new IllegalArgumentException("Commitments must use a category in this plan year");
    costYear.setCommitmentSchedule(schedule);
    return schedule;
  }

  private static AnnualCostSchedule schedule(RetirementAnnualCostYearEntity year) {
    return Objects.requireNonNullElse(year.getCommitmentSchedule(), AnnualCostSchedule.EMPTY);
  }

  private AnnualCosts annualCosts(
      RetirementPlanEntity plan, RetirementAnnualCostYearEntity costYear) {
    List<Group> rows = costGroups(costYear.getId());
    BigDecimal assignedMonthly =
        rows.stream()
            .map(Group::monthlyAmount)
            .filter(Objects::nonNull)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    ApprovedLivingCost approved =
        latestApprovedLivingCost(plan.getPortfolioId(), plan.getId(), costYear.getYear());
    BigDecimal plannedMonthly = monthlyAmount(plan.getAnnualLivingExpenses());
    BigDecimal totalMonthly = costYear.isCategoryBudget() ? assignedMonthly : plannedMonthly;
    if (!costYear.isCategoryBudget() && approved != null)
      totalMonthly = totalMonthly.max(approved.monthlyAmount());
    BigDecimal otherMonthly = totalMonthly.subtract(assignedMonthly).max(BigDecimal.ZERO);
    BigDecimal annualLiving = totalMonthly.multiply(TWELVE);
    return new AnnualCosts(
        plan.getId(),
        costYear.getYear(),
        plan.getName(),
        rows,
        totalMonthly,
        annualLiving,
        costYear.getAnnualExtras() == null
            ? plan.getAnnualDiscretionaryExpenses()
            : costYear.getAnnualExtras(),
        approved == null ? null : approved.year(),
        approved == null ? null : approved.monthlyAmount(),
        otherMonthly,
        schedule(costYear));
  }

  private List<Group> costGroups(Long yearId) {
    return groups.findGroupsWithCategories(yearId).stream()
        .map(
            row ->
                new Group(
                    row.getId(),
                    row.getName(),
                    row.getMonthlyAmount(),
                    row.getSortOrder(),
                    row.getCategoryId(),
                    row.getCategoryName()))
        .toList();
  }

  private ApprovedLivingCost latestApprovedLivingCost(
      Long portfolioId, Long planId, int throughYear) {
    return planningYears.findAllByPortfolioIdOrderByYearAsc(portfolioId).stream()
        .filter(year -> year.getYear() <= throughYear)
        .filter(year -> year.getStatus() == PlanningYearStatus.CLOSED)
        .filter(
            year -> {
              yearState.readInto(year);
              return Objects.equals(year.getBaselinePlanId(), planId);
            })
        .map(this::approvedLivingCost)
        .filter(Objects::nonNull)
        .max(Comparator.comparingInt(ApprovedLivingCost::year))
        .orElse(null);
  }

  private RetirementAnnualCostYearEntity ensureCostYear(RetirementPlanEntity plan, int year) {
    if (year < 1900 || year > 2200) throw new IllegalArgumentException("Year is out of range");
    Long planId = plan.getId();
    return costYears
        .findByPlanIdAndYear(planId, year)
        .orElseGet(
            () -> {
              RetirementAnnualCostYearEntity created = new RetirementAnnualCostYearEntity();
              created.setPlanId(planId);
              created.setPortfolioId(plan.getPortfolioId());
              created.setYear(year);
              created.setCreatedAt(Instant.now(clock));
              created = costYears.save(created);
              RetirementAnnualCostYearEntity target = created;
              costYears.findAllByPlanIdAndYearLessThanOrderByYearDesc(planId, year).stream()
                  .findFirst()
                  .ifPresent(
                      source -> {
                        groups
                            .findAllByYearIdOrderBySortOrderAscIdAsc(source.getId())
                            .forEach(
                                previous -> {
                                  RetirementAnnualCostGroupEntity copy =
                                      new RetirementAnnualCostGroupEntity();
                                  copy.setYearId(target.getId());
                                  copy.setPortfolioId(previous.getPortfolioId());
                                  copy.setCategoryId(previous.getCategoryId());
                                  copy.setName(previous.getName());
                                  copy.setMonthlyAmount(previous.getMonthlyAmount());
                                  copy.setSortOrder(previous.getSortOrder());
                                  Instant now = Instant.now(clock);
                                  copy.setCreatedAt(now);
                                  copy.setUpdatedAt(now);
                                  groups.save(copy);
                                });
                      });
              return target;
            });
  }

  private void touchPlan(RetirementPlanEntity plan) {
    plan.setUpdatedAt(Instant.now(clock));
    plans.save(plan);
  }

  private ApprovedLivingCost approvedLivingCost(RetirementPlanningYearEntity year) {
    var actual = year.getValues().get(PlanningValueKind.ACTUAL);
    var value = actual == null ? null : actual.get(PlanningMetric.CORE_SPENDING);
    return value == null || value.approvedValue() == null
        ? null
        : new ApprovedLivingCost(year.getYear(), monthlyAmount(value.approvedValue()));
  }

  private static BigDecimal monthlyAmount(BigDecimal annualAmount) {
    return annualAmount.divide(TWELVE, 2, RoundingMode.HALF_UP);
  }

  private RetirementPlanEntity getPlan(Long portfolioId, Long planId) {
    return plans
        .findByIdAndPortfolioId(planId, portfolioId)
        .filter(plan -> !plan.isArchived())
        .orElseThrow(RetirementPlanApi.PlanNotFoundException::new);
  }

  private static String normalizeName(String name) {
    if (name == null || name.isBlank())
      throw new IllegalArgumentException("Group name is required");
    String normalized = name.trim();
    if (normalized.length() > 120)
      throw new IllegalArgumentException("Group name must be 120 characters or fewer");
    return normalized;
  }

  private static void requireNonNegative(BigDecimal amount, String label) {
    if (amount == null || amount.signum() < 0)
      throw new IllegalArgumentException(label + " must be zero or greater");
  }

  private record ApprovedLivingCost(int year, BigDecimal monthlyAmount) {}
}
