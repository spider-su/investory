package com.smartbox.investory.app.bank;

import static com.smartbox.investory.retirement.api.model.PlanningMetric.CORE_SPENDING;
import static com.smartbox.investory.retirement.api.model.PlanningMetric.DISCRETIONARY_SPENDING;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.smartbox.investory.integrations.bank.BankStatementLedger.CoverageWindow;
import com.smartbox.investory.retirement.api.RetirementTimelineApi;
import com.smartbox.investory.retirement.api.model.PastPlanningYear;
import com.smartbox.investory.retirement.api.model.PlanningYearStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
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
                    2L,
                    2025,
                    Map.of(1L, 365, 2L, 31),
                    0,
                    money("100"),
                    money("80"),
                    money("20"),
                    List.of()))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("Incomplete statement coverage");
    verifyNoInteractions(timeline);
  }

  @Test
  void stagesExplicitSplitWithoutClosingOrRebaselining() {
    var windows =
        List.of(new CoverageWindow(1L, 33L, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31)));
    assertThatThrownBy(
            () ->
                bridge.stage(
                    2L, 2026, Map.of(1L, 365), 0, money("100"), money("80"), money("20"), windows))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("Only historical years can be staged");
    verifyNoInteractions(timeline);

    var afterClose =
        new BankReviewPlanningBridge(
            timeline, Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC));
    when(timeline.createHistoricalDraft(2L, 2026))
        .thenReturn(
            new PastPlanningYear(2026, PlanningYearStatus.DRAFT, null, null, Map.of(), Map.of()));

    afterClose.stage(
        2L, 2026, Map.of(1L, 365), 0, money("100.00000000"), money("80"), money("20"), windows);

    verify(timeline).createHistoricalDraft(2L, 2026);
    verify(timeline)
        .saveDraftManualValue(
            eq(2L),
            eq(2026),
            eq(CORE_SPENDING),
            eq(money("80")),
            contains("statement 33: 2026-01-01 through 2026-12-31"));
    verify(timeline)
        .saveDraftManualValue(
            eq(2L),
            eq(2026),
            eq(DISCRETIONARY_SPENDING),
            eq(money("20")),
            contains("statement 33: 2026-01-01 through 2026-12-31"));
    verifyNoMoreInteractions(timeline);
  }

  @Test
  void rejectsASplitThatDoesNotReconcileToTheNormalizedTotal() {
    assertThatThrownBy(
            () ->
                bridge.stage(
                    2L,
                    2025,
                    Map.of(1L, 365),
                    0,
                    money("100"),
                    money("80"),
                    money("19.99"),
                    List.of()))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("must sum to the booked total");
    verifyNoInteractions(timeline);
  }

  private static BigDecimal money(String value) {
    return new BigDecimal(value);
  }
}
