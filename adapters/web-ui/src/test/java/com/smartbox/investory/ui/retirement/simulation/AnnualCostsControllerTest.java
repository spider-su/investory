package com.smartbox.investory.ui.retirement.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class AnnualCostsControllerTest {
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
