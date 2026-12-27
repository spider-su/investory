package com.smartbox.investory.retirement.planning;

import static com.smartbox.investory.retirement.api.model.PlanningMetric.CORE_SPENDING;
import static com.smartbox.investory.retirement.api.model.PlanningMetric.DISCRETIONARY_SPENDING;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.smartbox.investory.profile.api.model.InvestmentProfile;
import com.smartbox.investory.retirement.api.model.PastPlanningYear;
import com.smartbox.investory.retirement.api.model.PlanningBaseline;
import com.smartbox.investory.retirement.api.model.PlanningMetricValue;
import com.smartbox.investory.retirement.api.model.PlanningValueSource;
import com.smartbox.investory.retirement.api.model.PlanningYearStatus;
import com.smartbox.investory.retirement.planning.application.*;
import com.smartbox.investory.retirement.planning.input.PlanEditorInputNormalizer;
import com.smartbox.investory.retirement.planning.presentation.PlanningCurrencyPresentationService;
import com.smartbox.investory.retirement.planning.reconciliation.PlanningReconciliationService;
import com.smartbox.investory.retirement.planning.review.RetirementPlanReviewService;
import com.smartbox.investory.retirement.planning.timeline.*;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class RetirementPlanningApplicationServiceTest {
  @Mock PlanningTimelineFacade timeline;
  @Mock PlanningCurrencyPresentationService presentation;
  @Mock AnnualPlanningRolloverService rollover;
  @Mock PlanningReconciliationService reconciliation;
  @Mock RetirementPlanReviewService planReviews;
  @Mock PlanEditorInputNormalizer editorInputNormalizer;
  @Mock InvestmentProfile profile;

  @Test
  void closingHistoricalYearAutomaticallyAdvancesTimeline() {
    var closed = mock(com.smartbox.investory.retirement.api.model.PastPlanningYear.class);
    when(timeline.closeHistoricalDraft(1L, 2025)).thenReturn(closed);
    var service = service();

    service.closeHistoricalDraft(1L, 2025);

    verify(timeline).closeHistoricalDraft(1L, 2025);
    verify(rollover).rollover(1L);
  }

  @Test
  void closingCurrentYearAutomaticallyAdvancesTimeline() {
    var closed = mock(com.smartbox.investory.retirement.api.model.PastPlanningYear.class);
    when(timeline.closeCurrentYear(1L, 2025, profile)).thenReturn(closed);
    var service = service();

    service.closeCurrentYear(1L, 2025, profile);

    verify(timeline).closeCurrentYear(1L, 2025, profile);
    verify(rollover).rollover(1L);
  }

  @Test
  void rebaselineUsesOnlyTheExplicitClosedYearApprovedSpending() {
    var core = new BigDecimal("22000.00");
    var discretionary = new BigDecimal("8000.00");
    var values =
        Map.of(
            CORE_SPENDING,
                new PlanningMetricValue(
                    CORE_SPENDING, null, core, PlanningValueSource.USER_OVERRIDE, null),
            DISCRETIONARY_SPENDING,
                new PlanningMetricValue(
                    DISCRETIONARY_SPENDING,
                    null,
                    discretionary,
                    PlanningValueSource.USER_OVERRIDE,
                    null));
    var baseline = mock(PlanningBaseline.class);
    when(timeline.pastYear(1L, 2024))
        .thenReturn(
            new PastPlanningYear(2024, PlanningYearStatus.CLOSED, null, null, values, Map.of()));

    service().rebaselineFromApprovedYear(1L, 2L, baseline, 2024);

    verify(planReviews).rebaselineWithSpending(1L, 2L, baseline, core, discretionary);
    verifyNoMoreInteractions(planReviews);
  }

  @Test
  void aReopenedYearCannotRebaselineAPlan() {
    when(timeline.pastYear(1L, 2025))
        .thenReturn(
            new PastPlanningYear(2025, PlanningYearStatus.DRAFT, null, null, Map.of(), Map.of()));

    assertThatThrownBy(
            () -> service().rebaselineFromApprovedYear(1L, 2L, mock(PlanningBaseline.class), 2025))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Finalize the planning year");
    verifyNoInteractions(planReviews);
  }

  private RetirementPlanningApplicationService service() {
    return new RetirementPlanningApplicationService(
        timeline, presentation, rollover, reconciliation, planReviews, editorInputNormalizer);
  }
}
