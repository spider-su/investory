package com.smartbox.investory.ui.retirement.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
  void comparesHistoryFrom2023AgainstTheSelectedBudgetAndIncludes2027ToDate() {
    var plans = mock(RetirementPlanClient.class);
    var comparison = mock(SpendingComparisonReader.class);
    var clock = Clock.fixed(Instant.parse("2027-02-10T12:00:00Z"), ZoneOffset.UTC);
    var controller =
        new AnnualCostsController(
            mock(ProfileClient.class),
            plans,
            mock(AnnualCostsClient.class),
            clock,
            comparison,
            mock(RetirementPresentationApi.class));
    when(plans.resolvePlanId(1L, 2L)).thenReturn(Optional.of(2L));
    var data = mock(SpendingComparisonReader.Comparison.class);
    when(comparison.loadAgainstBudget(eq(1L), eq(2L), eq(CurrencyType.PLN), eq(2027), any()))
        .thenReturn(Optional.of(data));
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
        false,
        model);

    assertThat((List<?>) model.getAttribute("historyYears"))
        .extracting(value -> ((AnnualCostsController.HistoryYear) value).year())
        .containsExactly(2023, 2024, 2025, 2026, 2027);
    var current =
        (AnnualCostsController.HistoryYear)
            ((List<?>) model.getAttribute("historyYears")).getLast();
    assertThat(current.through()).isEqualTo("2027-02-10");
    assertThat(current.elapsed()).isTrue();
  }

  @Test
  void proratesRecurringBudgetThroughTodayWithoutMixingEstimatesOrAnnualExtrasIntoVariance() {
    var through = LocalDate.of(2028, 1, 16);
    var recurring = row("RECURRING", "3720", "80", "32");
    var extras = row("ANNUAL_EXTRA", "1200", "50", "10");
    var outside = row("OUTSIDE_BUDGET", null, "1000", "0");

    var totals =
        AnnualCostsController.historyRows(
            List.of(recurring, extras, outside), through, true, false);
    assertThat(totals).hasSize(2);
    assertThat(totals.getFirst().planned()).isEqualByComparingTo("160");
    assertThat(totals.getFirst().actual()).isEqualByComparingTo("80");
    assertThat(totals.getFirst().estimated()).isEqualByComparingTo("32");
    assertThat(totals.getFirst().variance()).isEqualByComparingTo("-80");
    assertThat(totals.getFirst().percent()).isEqualByComparingTo("-50");
    assertThat(totals.getLast().planned()).isEqualByComparingTo("1200");
    assertThat(totals.getLast().variance()).isNull();

    var averages =
        AnnualCostsController.historyRows(List.of(recurring, extras), through, true, true);
    assertThat(averages.getFirst().planned()).isEqualByComparingTo("310");
    assertThat(averages.getFirst().actual()).isEqualByComparingTo("155");
    assertThat(averages.getFirst().estimated()).isEqualByComparingTo("62");
    assertThat(averages.getLast()).isEqualTo(totals.getLast());
  }

  private static SpendingComparisonReader.Row row(
      String bucket, String planned, String actual, String estimate) {
    return new SpendingComparisonReader.Row(
        null,
        bucket,
        planned == null ? null : new BigDecimal(planned),
        new BigDecimal(actual),
        new BigDecimal(estimate),
        null,
        null,
        1,
        bucket);
  }
}
