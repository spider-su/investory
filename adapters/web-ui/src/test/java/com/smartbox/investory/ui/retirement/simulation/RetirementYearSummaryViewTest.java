package com.smartbox.investory.ui.retirement.simulation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.smartbox.investory.retirement.api.model.*;
import com.smartbox.investory.retirement.api.model.PlanningTimeline;
import com.smartbox.investory.retirement.api.model.PlanningTimelineMoney;
import com.smartbox.investory.retirement.api.model.PlanningTimelineState;
import com.smartbox.investory.retirement.api.model.PlanningTimelineYear;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Retirement Year Summary View")
class RetirementYearSummaryViewTest {
  @Test
  void missingHistoricalReturnsAreNotZeroIncome() {
    var empty = new RetirementYearSummaryView.BucketSummary(null, null, null);
    var summary =
        new RetirementYearSummaryView(
            2026,
            41,
            "Actual",
            bd("257000"),
            bd("186234"),
            bd("-70766"),
            empty,
            empty,
            empty,
            empty,
            "Actual");
    assertNull(summary.annualIncome());
    assertNull(summary.gapAfterInvestmentReturns());
    assertEquals(bd("-70766"), summary.netCash());
  }

  @DisplayName("maps Canonical Returns And End Capital Into Summary Buckets")
  @Test
  void mapsCanonicalReturnsAndEndCapitalIntoSummaryBuckets() {
    var money =
        new PlanningTimelineMoney(
            bd("240000"),
            bd("176578"),
            bd("176578"),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            bd("23500"),
            null,
            bd("938900"),
            null,
            bd("620700"),
            null,
            bd("4550000"),
            null,
            null,
            null,
            null,
            bd("48000"),
            bd("46000"),
            null);
    var timeline =
        new PlanningTimeline(
            CurrencyType.PLN,
            List.of(
                new PlanningTimelineYear(
                    2027, 42, PlanningTimelineState.PROJECTED, null, null, null)));

    var summary = RetirementYearSummaryView.from(timeline, Map.of(2027, money)).get(2027);

    assertEquals("Projected", summary.state());
    assertEquals(bd("240000"), summary.spending());
    assertEquals(bd("-63422"), summary.netCash());
    assertEquals(bd("23500"), summary.cash().endValue());
    assertEquals(bd("48000"), summary.bonds().annualValue());
    assertEquals(bd("938900"), summary.bonds().endValue());
    assertEquals(bd("46000"), summary.equities().annualValue());
    assertEquals(bd("620700"), summary.equities().endValue());
    assertEquals(bd("176578"), summary.realEstate().annualValue());
    assertEquals(bd("4550000"), summary.realEstate().endValue());
    assertEquals("Funded", summary.status());
  }

  private static BigDecimal bd(String value) {
    return new BigDecimal(value);
  }
}
