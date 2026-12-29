package com.smartbox.investory.ui.retirement.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.SpendingBudget;
import com.smartbox.investory.retirement.api.RetirementPresentationApi;
import com.smartbox.investory.retirement.api.model.SimulationScenario;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.ui.profile.ProfileClient;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.ui.ExtendedModelMap;

class AnnualCostsControllerTest {
  @Test
  void showsHistoryWithoutSavedYearBudgetsAndReadsThe2027BenchmarkWithoutCreatingIt() {
    var plans = mock(RetirementPlanClient.class);
    var comparison = mock(SpendingComparisonReader.class);
    var annualCosts = mock(AnnualCostsClient.class);
    var clock = Clock.fixed(Instant.parse("2027-02-10T12:00:00Z"), ZoneOffset.UTC);
    var controller =
        new AnnualCostsController(
            mock(ProfileClient.class),
            plans,
            annualCosts,
            clock,
            comparison,
            mock(RetirementPresentationApi.class));
    when(plans.resolvePlanId(1L, 2L)).thenReturn(Optional.of(2L));
    var data = mock(SpendingComparisonReader.Comparison.class);
    when(comparison.load(eq(1L), eq(2L), eq(CurrencyType.PLN), any())).thenReturn(Optional.empty());
    when(comparison.loadObserved(eq(1L), eq(CurrencyType.PLN), any())).thenReturn(data);
    when(data.hasObservations()).thenReturn(true);
    when(data.rows()).thenReturn(List.of(row("RECURRING", "0", "80", "20")));
    when(comparison.savedBudget(1L, 2L, CurrencyType.PLN, 2027))
        .thenReturn(
            Optional.of(
                new SpendingBudget(
                    "Saved", List.of(), new BigDecimal("990"), new BigDecimal("120"))));
    var model = new ExtendedModelMap();

    controller.annualCosts(
        1L,
        2L,
        2027,
        SimulationScenario.BASE,
        CurrencyType.PLN,
        false,
        true,
        false,
        SpendingComparisonReader.Window.FULL_YEAR,
        null,
        model);

    assertThat((List<?>) model.getAttribute("historyYears"))
        .extracting(value -> ((AnnualCostsController.HistoryYear) value).year())
        .containsExactly(2023, 2024, 2025, 2026, 2027);
    var current =
        (AnnualCostsController.HistoryYear)
            ((List<?>) model.getAttribute("historyYears")).getLast();
    assertThat(current.through()).isEqualTo("2027-02-10");
    assertThat(current.elapsed()).isTrue();
    assertThat(current.savedBudget()).isFalse();
    assertThat(current.amounts().recurring()).isEqualByComparingTo("100");
    assertThat((AnnualCostsController.HistoryAmounts) model.getAttribute("historyBenchmark"))
        .satisfies(
            benchmark -> {
              assertThat(benchmark.recurring()).isEqualByComparingTo("1440");
              assertThat(benchmark.extras()).isEqualByComparingTo("990");
            });
    verifyNoInteractions(annualCosts);
  }

  @Test
  void combinesAssignedEstimatesOnceAndWithholdsPartialDifferences() {
    var through = LocalDate.of(2028, 1, 16);
    var period =
        AnnualCostsController.period(
            2028, 1, SpendingComparisonReader.Window.YEAR_TO_DATE, through);
    assertThat(
            period
                .plannedMonthEquivalent()
                .multiply(new BigDecimal("310"))
                .setScale(2, java.math.RoundingMode.HALF_UP))
        .isEqualByComparingTo("160");
    var data = mock(SpendingComparisonReader.Comparison.class);
    when(data.hasObservations()).thenReturn(true);
    when(data.expectedAccounts()).thenReturn(1);
    when(data.fullyCoveredAccounts()).thenReturn(1).thenReturn(0);
    when(data.rows())
        .thenReturn(
            List.of(
                row("RECURRING", "160", "80", "32"),
                row("ANNUAL_EXTRA", null, "50", "10"),
                row("OUTSIDE_BUDGET", null, "1000", "0"),
                row(null, "20", null, null)));
    when(data.annualExtras())
        .thenReturn(
            new SpendingComparisonReader.AnnualExtras(
                period.from(),
                through,
                new BigDecimal("50"),
                new BigDecimal("200"),
                new BigDecimal("150"),
                new BigDecimal("10"),
                null,
                List.of()));
    var summary =
        AnnualCostsController.summarize(
            data, period, SpendingComparisonReader.Window.YEAR_TO_DATE, true);
    assertThat(summary.planned()).isEqualByComparingTo("180");
    assertThat(summary.actual()).isEqualByComparingTo("112");
    assertThat(summary.difference()).isEqualByComparingTo("-68");
    assertThat(summary.rows()).hasSize(2);
    assertThat(summary.rows().getLast().planned()).isEqualByComparingTo("20");
    assertThat(summary.rows().getLast().actual()).isNull();
    assertThat(summary.rows().getLast().difference()).isNull();
    var partial =
        AnnualCostsController.summarize(
            data, period, SpendingComparisonReader.Window.YEAR_TO_DATE, true);
    assertThat(partial.actual()).isEqualByComparingTo("112");
    assertThat(partial.difference()).isNull();
    assertThat(partial.rows().getFirst().difference()).isNull();
  }

  private static SpendingComparisonReader.Row row(
      String bucket, String planned, String actual, String estimate) {
    return new SpendingComparisonReader.Row(
        null,
        bucket,
        planned == null ? null : new BigDecimal(planned),
        actual == null ? null : new BigDecimal(actual),
        estimate == null ? null : new BigDecimal(estimate),
        null,
        null,
        1,
        actual != null,
        bucket);
  }
}
