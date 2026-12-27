package com.smartbox.investory.app.bank;

import static com.smartbox.investory.retirement.api.model.PlanningMetric.CORE_SPENDING;
import static com.smartbox.investory.retirement.api.model.PlanningMetric.DISCRETIONARY_SPENDING;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.smartbox.investory.retirement.api.RetirementTimelineApi;
import com.smartbox.investory.retirement.api.model.PastPlanningYear;
import com.smartbox.investory.retirement.api.model.PlanningYearStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class BankReviewPlanningBridgeTest {
  private final RetirementTimelineApi timeline = mock(RetirementTimelineApi.class);
  private final BankReviewPlanningBridge bridge =
      new BankReviewPlanningBridge(
          timeline, Clock.fixed(Instant.parse("2026-07-01T00:00:00Z"), ZoneOffset.UTC));

  @Test
  void neverStagesPartialCoverageForPlanning() {
    assertThatThrownBy(
            () ->
                bridge.stage(
                    2L, 2025, Map.of(1L, 365, 2L, 31), 0, money("100"), money("80"), money("20")))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("Incomplete statement coverage");
    verifyNoInteractions(timeline);
  }

  @Test
  void stagesExplicitSplitWithoutClosingOrRebaselining() {
    when(timeline.createHistoricalDraft(2L, 2025))
        .thenReturn(
            new PastPlanningYear(2025, PlanningYearStatus.DRAFT, null, null, Map.of(), Map.of()));

    bridge.stage(2L, 2025, Map.of(1L, 365), 0, money("100.00000000"), money("80"), money("20"));

    verify(timeline).createHistoricalDraft(2L, 2025);
    verify(timeline)
        .saveDraftManualValue(
            eq(2L), eq(2025), eq(CORE_SPENDING), eq(money("80")), startsWith("Annual Bank Review"));
    verify(timeline)
        .saveDraftManualValue(
            eq(2L),
            eq(2025),
            eq(DISCRETIONARY_SPENDING),
            eq(money("20")),
            startsWith("Annual Bank Review"));
    verifyNoMoreInteractions(timeline);
  }

  @Test
  void rejectsASplitThatDoesNotReconcileToTheNormalizedTotal() {
    assertThatThrownBy(
            () ->
                bridge.stage(
                    2L, 2025, Map.of(1L, 365), 0, money("100"), money("80"), money("19.99")))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("must sum to the booked total");
    verifyNoInteractions(timeline);
  }

  private static BigDecimal money(String value) {
    return new BigDecimal(value);
  }
}
