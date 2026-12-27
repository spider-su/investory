package com.smartbox.investory.retirement.planning.application;

import com.smartbox.investory.profile.api.model.InvestmentProfile;
import com.smartbox.investory.retirement.analysis.*;
import com.smartbox.investory.retirement.api.RetirementPlanInputApi;
import com.smartbox.investory.retirement.api.RetirementPresentationApi;
import com.smartbox.investory.retirement.api.RetirementTimelineApi;
import com.smartbox.investory.retirement.api.model.*;
import com.smartbox.investory.retirement.api.model.NormalizedPlanInput;
import com.smartbox.investory.retirement.api.model.PlanEditorInput;
import com.smartbox.investory.retirement.planning.input.*;
import com.smartbox.investory.retirement.planning.presentation.*;
import com.smartbox.investory.retirement.planning.projection.*;
import com.smartbox.investory.retirement.planning.reconciliation.*;
import com.smartbox.investory.retirement.planning.review.*;
import com.smartbox.investory.retirement.planning.timeline.*;
import com.smartbox.investory.retirement.preview.*;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Application facade keeping web adapters behind the public retirement planning contract. */
@Service("retirementPlanningApplicationService")
@RequiredArgsConstructor
public class RetirementPlanningApplicationService
    implements RetirementPlanInputApi, RetirementTimelineApi, RetirementPresentationApi {
  private final PlanningTimelineFacade timeline;
  private final PlanningCurrencyPresentationService presentation;
  private final AnnualPlanningRolloverService rollover;
  private final PlanningReconciliationService reconciliation;
  private final RetirementPlanReviewService planReviews;
  private final PlanEditorInputNormalizer editorInputNormalizer;

  @Override
  @Transactional
  public void ensurePlanningTimeline(Long portfolioId) {
    rollover.rollover(portfolioId);
  }

  @Override
  public NormalizedPlanInput normalizePlanEditorInput(
      PlanEditorInput input, SimulationAssumptions base, CurrencyType displayCurrency) {
    PlanEditorInputNormalizer.Normalized normalized =
        editorInputNormalizer.normalize(input, base, displayCurrency);
    return new NormalizedPlanInput(normalized.assumptions(), normalized.warnings());
  }

  @Override
  public PastPlanningYear createHistoricalDraft(Long portfolioId, int year) {
    return timeline.createHistoricalDraft(portfolioId, year);
  }

  @Override
  public PastPlanningYear seedHistoricalBaselineFromPlan(
      Long portfolioId,
      int year,
      Long planId,
      InvestmentProfile profile,
      SimulationAssumptions assumptions) {
    return timeline.seedHistoricalBaselineFromPlan(portfolioId, year, planId, profile, assumptions);
  }

  @Override
  public List<Integer> prefillHistoricalYears(Long portfolioId, int planStartYear) {
    return timeline.prefillHistoricalYears(portfolioId, planStartYear);
  }

  @Override
  public PastPlanningYear refreshHistoricalDerivedValues(Long portfolioId, int year) {
    return timeline.refreshHistoricalDerivedValues(portfolioId, year);
  }

  @Override
  public YearReviewMode reviewMode(Long portfolioId, int year) {
    return timeline.reviewMode(portfolioId, year);
  }

  @Override
  public PlanningTimeline loadForwardTimeline(
      Long portfolioId, RetirementProjection projection, SimulationScenario scenario) {
    return timeline.loadForwardTimeline(portfolioId, projection, scenario);
  }

  @Override
  public PastPlanningYear pastYear(Long portfolioId, int year) {
    return timeline.pastYear(portfolioId, year);
  }

  @Override
  public YearReview yearReview(PastPlanningYear year) {
    return timeline.yearReview(year);
  }

  @Override
  public boolean isHistoricalMetricEditable(Long portfolioId, int year, PlanningMetric metric) {
    return timeline.isHistoricalMetricEditable(portfolioId, year, metric);
  }

  @Override
  public PlanningYearCloseStatus historicalCloseStatus(Long portfolioId, int year) {
    return timeline.historicalCloseStatus(portfolioId, year);
  }

  @Override
  public void setCurrentBaseline(
      Long portfolioId,
      int year,
      Long planId,
      InvestmentProfile profile,
      SimulationAssumptions assumptions) {
    timeline.setCurrentBaseline(portfolioId, year, planId, profile, assumptions);
  }

  @Override
  public void saveCurrentManualValue(
      Long portfolioId, int year, PlanningMetric metric, BigDecimal amount, String note) {
    timeline.saveCurrentManualValue(portfolioId, year, metric, amount, note);
  }

  @Override
  public void saveDraftManualValue(
      Long portfolioId, int year, PlanningMetric metric, BigDecimal amount, String note) {
    timeline.saveDraftManualValue(portfolioId, year, metric, amount, note);
  }

  @Override
  @Transactional
  public PastPlanningYear closeCurrentYear(Long portfolioId, int year, InvestmentProfile profile) {
    PastPlanningYear closed = timeline.closeCurrentYear(portfolioId, year, profile);
    rollover.rollover(portfolioId);
    return closed;
  }

  @Override
  @Transactional
  public PastPlanningYear closeHistoricalDraft(Long portfolioId, int year) {
    PastPlanningYear closed = timeline.closeHistoricalDraft(portfolioId, year);
    rollover.rollover(portfolioId);
    return closed;
  }

  @Override
  public void reopenHistoricalYear(Long portfolioId, int year) {
    timeline.reopenHistoricalYear(portfolioId, year);
  }

  @Override
  public HistoricalReconciliation reconcile(Long portfolioId, PastPlanningYear planningYear) {
    return reconciliation.reconcile(portfolioId, planningYear);
  }

  @Override
  public void rebaseline(Long portfolioId, Long planId, PlanningBaseline baseline) {
    planReviews.rebaseline(portfolioId, planId, baseline);
  }

  @Override
  @Transactional
  public void rebaselineFromApprovedYear(
      Long portfolioId, Long planId, PlanningBaseline baseline, int approvedYear) {
    var historical = timeline.pastYear(portfolioId, approvedYear);
    if (historical.status() != PlanningYearStatus.CLOSED) {
      throw new IllegalStateException("Finalize the planning year before using its spending");
    }
    var core = historical.values().get(PlanningMetric.CORE_SPENDING);
    var discretionary = historical.values().get(PlanningMetric.DISCRETIONARY_SPENDING);
    if (core == null
        || discretionary == null
        || core.approvedValue() == null
        || discretionary.approvedValue() == null) {
      throw new IllegalStateException("Both historical spending amounts must be approved");
    }
    planReviews.rebaselineWithSpending(
        portfolioId, planId, baseline, core.approvedValue(), discretionary.approvedValue());
  }

  @Override
  public BigDecimal toDisplay(BigDecimal canonical, CurrencyType display) {
    return presentation.toDisplay(canonical, display);
  }

  @Override
  public BigDecimal fromDisplay(
      BigDecimal amount, CurrencyType display, BigDecimal fallbackCanonicalAmount) {
    return presentation.fromDisplay(amount, display, fallbackCanonicalAmount);
  }

  @Override
  public PastPlanningYear display(PastPlanningYear past, CurrencyType display) {
    return presentation.display(past, display);
  }

  @Override
  public HistoricalReconciliationView displayReconciliation(
      HistoricalReconciliation value, CurrencyType display) {
    return presentation.displayReconciliation(value, display);
  }

  @Override
  public PlanningProfileMoney displayProfile(InvestmentProfile profile, CurrencyType display) {
    return presentation.displayProfile(profile, display);
  }

  @Override
  public Map<SimulationScenario, SimulationDecisionSummaryMoney> displaySummaries(
      Map<SimulationScenario, SimulationDecisionSummary> summaries, CurrencyType display) {
    return presentation.displaySummaries(summaries, display);
  }

  @Override
  public Map<Integer, PlanningTimelineMoney> displayTimelineMoney(
      PlanningTimeline value, CurrencyType currency) {
    return presentation.displayTimelineMoney(value, currency);
  }

  @Override
  public Map<Integer, PlanningTimelineMoney> displayTimelineMoney(
      PlanningTimeline value, CurrencyType currency, SimulationAssumptions assumptions) {
    return presentation.displayTimelineMoney(value, currency, assumptions);
  }

  @Override
  public PlanRiskView displayPlanRisks(
      SimulationSensitivityAnalysis analysis, CurrencyType source, CurrencyType display) {
    return presentation.displayPlanRisks(analysis, source, display);
  }

  @Override
  public PlanningFlexibilityMoney displayPlanningFlexibility(
      SustainableSpendingAnalysis spending,
      RetirementAgeAnalysis retirement,
      CurrencyType source,
      CurrencyType display) {
    return presentation.displayPlanningFlexibility(spending, retirement, source, display);
  }

  @Override
  public SimulationChartData displayCharts(SimulationChartData charts, CurrencyType display) {
    return presentation.displayCharts(charts, display);
  }
}
