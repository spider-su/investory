package com.smartbox.investory.app.bank;

import static com.smartbox.investory.retirement.api.model.PlanningMetric.CORE_SPENDING;
import static com.smartbox.investory.retirement.api.model.PlanningMetric.DISCRETIONARY_SPENDING;

import com.smartbox.investory.retirement.api.RetirementTimelineApi;
import com.smartbox.investory.retirement.api.model.PlanningYearStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Year;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class BankReviewPlanningBridge {
  private static final String REVIEW_NOTE =
      "Annual Bank Review: normalized booked spending with full registered-account coverage; owner confirmed scope and split.";

  private final RetirementTimelineApi timeline;
  private final Clock clock;

  public BankReviewPlanningBridge(RetirementTimelineApi timeline, Clock clock) {
    this.timeline = timeline;
    this.clock = clock;
  }

  String blocker(int year, Map<Long, Integer> coverage, int unresolved, BigDecimal netSpending) {
    if (year >= Year.now(clock).getValue()) return "Only historical years can be staged";
    if (coverage.isEmpty()
        || coverage.values().stream().anyMatch(days -> days != Year.of(year).length())) {
      return "Incomplete statement coverage";
    }
    if (unresolved != 0) return "Resolve all unclassified bank bookings first";
    if (netSpending == null || netSpending.signum() < 0) {
      return "Non-negative normalized spending is required";
    }
    return null;
  }

  @Transactional
  public void stage(
      long profileId,
      int year,
      Map<Long, Integer> coverage,
      int unresolved,
      BigDecimal netSpending,
      BigDecimal core,
      BigDecimal discretionary) {
    String blocker = blocker(year, coverage, unresolved, netSpending);
    if (blocker != null) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, blocker);
    }
    if (!validSplitAmount(core)
        || !validSplitAmount(discretionary)
        || core.add(discretionary).compareTo(displayAmount(netSpending)) != 0) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Core and discretionary spending must sum to the booked total");
    }
    if (timeline.createHistoricalDraft(profileId, year).status() == PlanningYearStatus.CLOSED) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Reopen this Planning year first");
    }
    timeline.saveDraftManualValue(profileId, year, CORE_SPENDING, core, REVIEW_NOTE);
    timeline.saveDraftManualValue(
        profileId, year, DISCRETIONARY_SPENDING, discretionary, REVIEW_NOTE);
  }

  static BigDecimal displayAmount(BigDecimal amount) {
    return amount.setScale(2, RoundingMode.HALF_UP);
  }

  private static boolean validSplitAmount(BigDecimal amount) {
    return amount.signum() >= 0 && amount.stripTrailingZeros().scale() <= 2;
  }
}
