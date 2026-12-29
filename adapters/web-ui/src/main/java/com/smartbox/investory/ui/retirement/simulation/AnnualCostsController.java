package com.smartbox.investory.ui.retirement.simulation;

import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.AnnualCosts;
import com.smartbox.investory.retirement.api.RetirementPresentationApi;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule;
import com.smartbox.investory.retirement.api.model.SimulationScenario;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.ui.profile.ProfileClient;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.Month;
import java.time.Year;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
public class AnnualCostsController {
  private static final List<String> DISTRIBUTION_COLORS =
      List.of("#376cd5", "#00916d", "#d37100", "#0891b2", "#a16207", "#8b5cf6", "#db2031");
  private static final String OTHER_DISTRIBUTION_COLOR = "#748094";
  private static final int FIRST_SPENDING_HISTORY_YEAR = 2023;

  private final ProfileClient profiles;
  private final RetirementPlanClient plans;
  private final AnnualCostsClient annualCosts;
  private final RetirementPresentationApi presentation;
  private final Clock clock;
  private final SpendingComparisonReader comparison;

  public AnnualCostsController(
      ProfileClient profiles,
      RetirementPlanClient plans,
      AnnualCostsClient annualCosts,
      Clock clock,
      SpendingComparisonReader comparison,
      @Qualifier("retirementPlanningApplicationService") RetirementPresentationApi presentation) {
    this.profiles = profiles;
    this.plans = plans;
    this.annualCosts = annualCosts;
    this.clock = clock;
    this.presentation = presentation;
    this.comparison = comparison;
  }

  @GetMapping("/portfolios/{portfolioId}/simulation/annual-costs")
  public String annualCosts(
      @PathVariable Long portfolioId,
      @RequestParam(required = false) Long planId,
      @RequestParam(required = false) Integer year,
      @RequestParam(defaultValue = "BASE") SimulationScenario selectedScenario,
      @RequestParam(required = false) CurrencyType planningDisplayCurrency,
      @RequestParam(defaultValue = "false") boolean compare,
      @RequestParam(defaultValue = "false") boolean history,
      @RequestParam(defaultValue = "false") boolean monthlyAverage,
      @RequestParam(defaultValue = "FULL_YEAR") SpendingComparisonReader.Window window,
      @RequestParam(required = false) Integer month,
      @RequestParam(defaultValue = "false") boolean actualDonut,
      Model model) {
    int selectedYear = year == null ? Year.now(clock).getValue() : year;
    var profile = profiles.loadProfile(portfolioId);
    CurrencyType currency =
        (compare || history) && planningDisplayCurrency != null
            ? planningDisplayCurrency
            : profile.currency();
    Long selectedPlanId = plans.resolvePlanId(portfolioId, planId).orElse(null);
    model.addAttribute("portfolioId", portfolioId);
    model.addAttribute("profile", profile);
    model.addAttribute("planningDisplayCurrency", currency);
    model.addAttribute("selectedScenario", selectedScenario);
    model.addAttribute("selectedPlanId", selectedPlanId);
    model.addAttribute("selectedYear", selectedYear);
    var savedPlans = plans.listPlans(portfolioId);
    model.addAttribute("plans", savedPlans);
    model.addAttribute("noSavedPlan", selectedPlanId == null);
    model.addAttribute("compare", compare);
    model.addAttribute("history", history);
    model.addAttribute("monthlyAverage", monthlyAverage);
    model.addAttribute("window", window);
    model.addAttribute("actualDonut", actualDonut);
    var today = LocalDate.now(clock);
    int selectedMonth =
        month == null ? (selectedYear > today.getYear() ? 1 : today.getMonthValue()) : month;
    if (selectedYear < 1900 || selectedYear > 2200 || selectedMonth < 1 || selectedMonth > 12) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid comparison period");
    }
    model.addAttribute("selectedMonth", selectedMonth);
    model.addAttribute("months", Month.values());
    if ((history || compare) && selectedPlanId != null) {
      model.addAttribute(
          "planName",
          savedPlans.stream()
              .filter(plan -> selectedPlanId.equals(plan.id()))
              .map(plan -> plan.name())
              .findFirst()
              .orElse("Saved plan"));
      if (history) {
        model.addAttribute(
            "historyYears",
            history(portfolioId, selectedPlanId, currency, selectedYear, today, monthlyAverage));
        return "annual-costs";
      }
      var period = period(selectedYear, selectedMonth, window, today);
      model.addAttribute("comparisonPeriod", period);
      model.addAttribute(
          "comparisonDrillDownThrough",
          period.observationThrough().isBefore(period.from())
              ? period.through()
              : period.observationThrough());
      comparison
          .load(portfolioId, selectedPlanId, currency, period)
          .ifPresent(
              data -> {
                model.addAttribute("comparison", data);
                var rows = new ArrayList<DistributionRow>();
                for (var row : data.rows()) {
                  var amount = actualDonut ? row.actual() : row.planned();
                  if (amount != null && amount.signum() > 0) {
                    rows.add(
                        new DistributionRow(
                            row.label(),
                            amount,
                            DISTRIBUTION_COLORS.get(rows.size() % DISTRIBUTION_COLORS.size()),
                            amount));
                  }
                }
                model.addAttribute("distributionRows", rows);
                model.addAttribute("distributionGradient", distributionGradient(rows));
                model.addAttribute(
                    "distributionTotal",
                    rows.stream()
                        .map(DistributionRow::monthlyAmount)
                        .reduce(BigDecimal.ZERO, BigDecimal::add));
              });
      return "annual-costs";
    }
    if (selectedPlanId != null) {
      var costs = annualCosts.load(portfolioId, selectedPlanId, selectedYear);
      model.addAttribute("planName", costs.planName());
      if (!costs.commitmentSchedule().commitments().isEmpty()) {
        model.addAttribute(
            "tracking", tracking(portfolioId, costs, currency, selectedMonth, today));
      }
      List<CostGroupRow> groupRows =
          costs.groups().stream()
              .map(
                  group ->
                      new CostGroupRow(
                          group.id(),
                          group.name(),
                          presentation.toDisplay(group.monthlyAmount(), currency),
                          group.categoryName()))
              .toList();
      model.addAttribute("costGroups", groupRows);
      BigDecimal distributionTotal = sumMonthly(costs.groups()).add(costs.otherMonthlyCosts());
      List<DistributionRow> distributionRows =
          distributionRows(costs.groups(), costs.otherMonthlyCosts(), distributionTotal, currency);
      model.addAttribute("distributionRows", distributionRows);
      model.addAttribute("distributionTotal", display(distributionTotal, currency));
      model.addAttribute("distributionGradient", distributionGradient(distributionRows));
      model.addAttribute("assignedMonthlyCosts", display(sumMonthly(costs.groups()), currency));
      model.addAttribute("otherMonthlyCosts", display(costs.otherMonthlyCosts(), currency));
      model.addAttribute("monthlyLivingCosts", display(costs.monthlyLivingCosts(), currency));
      model.addAttribute("annualLivingCosts", display(costs.annualLivingCosts(), currency));
      model.addAttribute("annualExtras", display(costs.annualExtras(), currency));
      var monthlyExtras =
          costs.annualExtras().divide(BigDecimal.valueOf(12), 2, RoundingMode.HALF_UP);
      model.addAttribute("monthlyAdditionalCosts", display(monthlyExtras, currency));
      model.addAttribute(
          "monthlyEquivalent", display(costs.monthlyLivingCosts().add(monthlyExtras), currency));
      model.addAttribute(
          "totalAnnualCosts",
          display(costs.annualLivingCosts().add(costs.annualExtras()), currency));
      model.addAttribute("approvedYear", costs.approvedYear());
      model.addAttribute(
          "approvedMonthlyLivingCosts",
          costs.approvedMonthlyLivingCosts() == null
              ? null
              : display(costs.approvedMonthlyLivingCosts(), currency));
    }
    return "annual-costs";
  }

  private List<HistoryYear> history(
      long portfolioId,
      long planId,
      CurrencyType currency,
      int budgetYear,
      LocalDate today,
      boolean monthlyAverage) {
    var result = new ArrayList<HistoryYear>();
    int firstYear = Math.min(budgetYear - 2, FIRST_SPENDING_HISTORY_YEAR);
    int lastYear = Math.min(budgetYear, today.getYear());
    for (int year = firstYear; year <= lastYear; year++) {
      boolean elapsed = year == today.getYear();
      var from = LocalDate.of(year, 1, 1);
      var through = elapsed ? today : LocalDate.of(year, 12, 31);
      var period = new SpendingComparisonReader.Period(from, through, 12, true, today);
      var data = comparison.loadAgainstBudget(portfolioId, planId, currency, budgetYear, period);
      if (data.isPresent()) {
        result.add(
            new HistoryYear(
                year,
                from,
                through,
                elapsed,
                data.get(),
                historyRows(data.get().rows(), through, elapsed, monthlyAverage)));
      }
    }
    return List.copyOf(result);
  }

  static List<HistoryRow> historyRows(
      List<SpendingComparisonReader.Row> rows,
      LocalDate through,
      boolean elapsed,
      boolean monthlyAverage) {
    var twelve = BigDecimal.valueOf(12);
    var months =
        elapsed
            ? BigDecimal.valueOf(through.getMonthValue() - 1L)
                .add(
                    BigDecimal.valueOf(through.getDayOfMonth())
                        .divide(
                            BigDecimal.valueOf(through.lengthOfMonth()), 8, RoundingMode.HALF_UP))
            : twelve;
    return rows.stream()
        .filter(row -> !"OUTSIDE_BUDGET".equals(row.drillDownBucket()))
        .map(
            row -> {
              boolean extra = "ANNUAL_EXTRA".equals(row.drillDownBucket());
              var divisor = monthlyAverage && !extra ? months : BigDecimal.ONE;
              var planned = extra ? row.planned() : divided(row.planned(), twelve);
              if (!extra && !monthlyAverage && row.planned() != null) {
                planned = row.planned().multiply(months).divide(twelve, 2, RoundingMode.HALF_UP);
              }
              var actual = divided(row.actual(), divisor);
              var variance =
                  actual == null || planned == null || (extra && elapsed)
                      ? null
                      : actual.subtract(planned);
              var percent =
                  variance == null || planned.signum() == 0
                      ? null
                      : variance.movePointRight(2).divide(planned, 1, RoundingMode.HALF_UP);
              return new HistoryRow(
                  row.categoryId(),
                  row.label(),
                  row.drillDownBucket(),
                  planned,
                  actual,
                  divided(row.estimated(), divisor),
                  variance,
                  percent);
            })
        .toList();
  }

  private static BigDecimal divided(BigDecimal value, BigDecimal divisor) {
    return value == null ? null : value.divide(divisor, 2, RoundingMode.HALF_UP);
  }

  public record HistoryYear(
      int year,
      LocalDate from,
      LocalDate through,
      boolean elapsed,
      SpendingComparisonReader.Comparison comparison,
      List<HistoryRow> rows) {}

  public record HistoryRow(
      Long categoryId,
      String label,
      String bucket,
      BigDecimal planned,
      BigDecimal actual,
      BigDecimal estimated,
      BigDecimal variance,
      BigDecimal percent) {}

  private Tracking tracking(
      long portfolioId, AnnualCosts costs, CurrencyType currency, int month, LocalDate today) {
    var monthPeriod = period(costs.year(), month, SpendingComparisonReader.Window.MONTH, today);
    var ytdPeriod =
        period(costs.year(), month, SpendingComparisonReader.Window.YEAR_TO_DATE, today);
    var monthComparison = comparison.load(portfolioId, costs.planId(), currency, monthPeriod);
    var monthly = recurringRows(monthComparison);
    var ytd =
        ytdPeriod.plannedMonths() == 0
            ? Map.<Long, SpendingComparisonReader.Row>of()
            : recurringRows(comparison.load(portfolioId, costs.planId(), currency, ytdPeriod));
    var schedule = costs.commitmentSchedule();
    var byCategory =
        schedule.commitments().stream()
            .collect(Collectors.groupingBy(AnnualCostSchedule.Commitment::categoryId));
    var rows =
        costs.groups().stream()
            .map(
                group -> {
                  var committed =
                      new AnnualCostSchedule(byCategory.getOrDefault(group.categoryId(), List.of()))
                          .month(costs.year(), Month.of(month))
                          .regularCommitment();
                  var monthSpend = monthly.get(group.categoryId());
                  var yearSpend = ytd.get(group.categoryId());
                  return new TrackingRow(
                      group.categoryId(),
                      group.name(),
                      display(group.monthlyAmount(), currency),
                      display(committed, currency),
                      monthSpend == null ? null : monthSpend.actual(),
                      yearSpend == null ? null : yearSpend.actual(),
                      display(
                          group
                              .monthlyAmount()
                              .multiply(BigDecimal.valueOf(ytdPeriod.plannedMonths())),
                          currency),
                      yearSpend == null ? null : yearSpend.variance());
                })
            .toList();
    var yearTotals = schedule.year(costs.year());
    var averageScheduled =
        yearTotals.scheduled().divide(BigDecimal.valueOf(12), 2, RoundingMode.HALF_UP);
    var averageCommitted =
        yearTotals.regularCommitment().divide(BigDecimal.valueOf(12), 2, RoundingMode.HALF_UP);
    var monthTotals = schedule.month(costs.year(), Month.of(month));
    return new Tracking(
        rows,
        monthPeriod,
        ytdPeriod,
        monthComparison
            .map(SpendingComparisonReader.Comparison::commitmentMatches)
            .orElse(List.of()),
        display(monthTotals.scheduled(), currency),
        display(monthTotals.manual(), currency),
        display(monthTotals.externalEstimate(), currency),
        display(averageScheduled, currency),
        display(averageCommitted, currency),
        display(costs.monthlyLivingCosts().subtract(averageCommitted), currency));
  }

  private static Map<Long, SpendingComparisonReader.Row> recurringRows(
      java.util.Optional<SpendingComparisonReader.Comparison> result) {
    return result.stream()
        .flatMap(data -> data.rows().stream())
        .filter(row -> row.categoryId() != null && "RECURRING".equals(row.drillDownBucket()))
        .collect(Collectors.toMap(SpendingComparisonReader.Row::categoryId, row -> row));
  }

  public record Tracking(
      List<TrackingRow> rows,
      SpendingComparisonReader.Period monthPeriod,
      SpendingComparisonReader.Period ytdPeriod,
      List<SpendingComparisonReader.CommitmentMatch> commitmentMatches,
      BigDecimal scheduled,
      BigDecimal manual,
      BigDecimal externalEstimate,
      BigDecimal averageScheduled,
      BigDecimal averageCommitted,
      BigDecimal flexible) {}

  public record TrackingRow(
      Long categoryId,
      String name,
      BigDecimal planned,
      BigDecimal committed,
      BigDecimal actualMonth,
      BigDecimal actualYtd,
      BigDecimal plannedYtd,
      BigDecimal variance) {}

  static SpendingComparisonReader.Period period(
      int year, int month, SpendingComparisonReader.Window window, LocalDate today) {
    var first = LocalDate.of(year, 1, 1);
    var last = LocalDate.of(year, 12, 31);
    return switch (window) {
      case MONTH -> {
        var selected = YearMonth.of(year, month);
        yield new SpendingComparisonReader.Period(
            selected.atDay(1), selected.atEndOfMonth(), 1, false, today);
      }
      case YEAR_TO_DATE -> {
        var through = year <= today.getYear() ? (year == today.getYear() ? today : last) : first;
        yield new SpendingComparisonReader.Period(
            first, through, year > today.getYear() ? 0 : through.getMonthValue(), false, today);
      }
      case FULL_YEAR -> new SpendingComparisonReader.Period(first, last, 12, true, today);
    };
  }

  @PostMapping("/portfolios/{portfolioId}/simulation/annual-costs/groups")
  public String saveGroup(
      @PathVariable Long portfolioId,
      @RequestParam Long planId,
      @RequestParam int year,
      @RequestParam(required = false) Long groupId,
      @RequestParam String name,
      @RequestParam BigDecimal monthlyAmount,
      @RequestParam(defaultValue = "BASE") SimulationScenario selectedScenario,
      RedirectAttributes redirect) {
    CurrencyType currency = resolveCurrency(portfolioId);
    try {
      annualCosts.saveGroup(
          portfolioId,
          planId,
          year,
          groupId,
          name,
          presentation.fromDisplay(monthlyAmount, currency, null));
    } catch (IllegalArgumentException exception) {
      redirect.addFlashAttribute("annualCostsError", exception.getMessage());
    }
    return redirect(portfolioId, planId, year, currency, selectedScenario);
  }

  @PostMapping("/portfolios/{portfolioId}/simulation/annual-costs/groups/{groupId}/delete")
  public String deleteGroup(
      @PathVariable Long portfolioId,
      @PathVariable Long groupId,
      @RequestParam Long planId,
      @RequestParam int year,
      @RequestParam(defaultValue = "BASE") SimulationScenario selectedScenario) {
    CurrencyType currency = resolveCurrency(portfolioId);
    annualCosts.deleteGroup(portfolioId, planId, year, groupId);
    return redirect(portfolioId, planId, year, currency, selectedScenario);
  }

  @PostMapping("/portfolios/{portfolioId}/simulation/annual-costs/annual")
  public String saveAnnualExtras(
      @PathVariable Long portfolioId,
      @RequestParam Long planId,
      @RequestParam int year,
      @RequestParam BigDecimal annualAmount,
      @RequestParam(defaultValue = "BASE") SimulationScenario selectedScenario,
      RedirectAttributes redirect) {
    CurrencyType currency = resolveCurrency(portfolioId);
    try {
      annualCosts.saveAnnualExtras(
          portfolioId, planId, year, presentation.fromDisplay(annualAmount, currency, null));
    } catch (IllegalArgumentException exception) {
      redirect.addFlashAttribute("annualCostsError", exception.getMessage());
    }
    return redirect(portfolioId, planId, year, currency, selectedScenario);
  }

  private BigDecimal display(BigDecimal amount, CurrencyType currency) {
    return presentation.toDisplay(amount, currency);
  }

  private BigDecimal sumMonthly(
      List<com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.Group> groups) {
    return groups.stream()
        .map(com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.Group::monthlyAmount)
        .reduce(BigDecimal.ZERO, BigDecimal::add);
  }

  private List<DistributionRow> distributionRows(
      List<com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.Group> groups,
      BigDecimal otherMonthly,
      BigDecimal total,
      CurrencyType currency) {
    List<DistributionRow> rows = new ArrayList<>();
    for (int i = 0; i < groups.size(); i++) {
      var group = groups.get(i);
      if (group.monthlyAmount().signum() <= 0) continue;
      rows.add(
          new DistributionRow(
              group.name(),
              display(group.monthlyAmount(), currency),
              DISTRIBUTION_COLORS.get(i % DISTRIBUTION_COLORS.size()),
              group.monthlyAmount()));
    }
    if (otherMonthly.signum() > 0) {
      rows.add(
          new DistributionRow(
              "Other", display(otherMonthly, currency), OTHER_DISTRIBUTION_COLOR, otherMonthly));
    }
    if (total.signum() <= 0) return List.of();
    return rows;
  }

  private static String distributionGradient(List<DistributionRow> rows) {
    BigDecimal total =
        rows.stream()
            .map(DistributionRow::canonicalAmount)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    if (total.signum() <= 0) return "conic-gradient(var(--iv-surface-muted) 0% 100%)";
    StringBuilder gradient = new StringBuilder("conic-gradient(");
    BigDecimal start = BigDecimal.ZERO;
    for (int i = 0; i < rows.size(); i++) {
      DistributionRow row = rows.get(i);
      BigDecimal end =
          i == rows.size() - 1
              ? BigDecimal.valueOf(100)
              : start.add(
                  row.canonicalAmount()
                      .multiply(BigDecimal.valueOf(100))
                      .divide(total, 2, RoundingMode.HALF_UP));
      if (i > 0) gradient.append(", ");
      gradient
          .append(row.color())
          .append(' ')
          .append(start.stripTrailingZeros().toPlainString())
          .append("% ")
          .append(end.stripTrailingZeros().toPlainString())
          .append('%');
      start = end;
    }
    return gradient.append(')').toString();
  }

  private CurrencyType resolveCurrency(Long portfolioId) {
    return profiles.loadProfile(portfolioId).currency();
  }

  private static String redirect(
      Long portfolioId, Long planId, int year, CurrencyType currency, SimulationScenario scenario) {
    return "redirect:/portfolios/"
        + portfolioId
        + "/simulation/annual-costs?planId="
        + planId
        + "&year="
        + year
        + "&planningDisplayCurrency="
        + currency
        + "&selectedScenario="
        + scenario;
  }

  private record CostGroupRow(
      Long id, String name, BigDecimal monthlyAmount, String categoryName) {}

  private record DistributionRow(
      String name, BigDecimal monthlyAmount, String color, BigDecimal canonicalAmount) {}
}
