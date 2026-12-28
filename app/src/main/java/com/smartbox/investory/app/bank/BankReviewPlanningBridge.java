package com.smartbox.investory.app.bank;

import static com.smartbox.investory.retirement.api.model.PlanningMetric.CORE_SPENDING;
import static com.smartbox.investory.retirement.api.model.PlanningMetric.DISCRETIONARY_SPENDING;

import com.smartbox.investory.integrations.bank.BankStatementLedger.CoverageWindow;
import com.smartbox.investory.retirement.api.RetirementTimelineApi;
import com.smartbox.investory.retirement.api.model.PlanningYearStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Year;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class BankReviewPlanningBridge {
  private static final String REVIEW_NOTE =
      "Annual Bank Review: booked spending at booking-date FX; owner confirmed full account scope and split. Verified coverage: ";

  private final RetirementTimelineApi timeline;
  private final Clock clock;

  public BankReviewPlanningBridge(RetirementTimelineApi timeline, Clock clock) {
    this.timeline = timeline;
    this.clock = clock;
  }

  String blocker(int year, Map<Long, Integer> coverage, int unresolved, BigDecimal netSpending) {
    return blockers(year, coverage, unresolved, netSpending).stream().findFirst().orElse(null);
  }

  List<String> blockers(
      int year, Map<Long, Integer> coverage, int unresolved, BigDecimal netSpending) {
    var blockers = new ArrayList<String>();
    if (year >= Year.now(clock).getValue()) blockers.add("Only historical years can be staged");
    if (coverage.isEmpty()
        || coverage.values().stream().anyMatch(days -> days != Year.of(year).length())) {
      blockers.add("Incomplete statement coverage");
    }
    if (unresolved != 0) blockers.add("Resolve all unclassified bank bookings first");
    if (netSpending == null || netSpending.signum() < 0) {
      blockers.add("Factual net spending is unavailable or negative");
    }
    return List.copyOf(blockers);
  }

  @Transactional
  public void stage(
      long profileId,
      int year,
      Map<Long, Integer> coverage,
      int unresolved,
      BigDecimal netSpending,
      BigDecimal core,
      BigDecimal discretionary,
      List<CoverageWindow> evidence) {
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
    if (evidence.isEmpty()) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY, "Verified statement windows are required");
    }
    if (timeline.createHistoricalDraft(profileId, year).status() == PlanningYearStatus.CLOSED) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Reopen this Planning year first");
    }
    String note =
        REVIEW_NOTE
            + evidence.stream()
                .map(
                    window ->
                        "account %d, statement %d: %s through %s"
                            .formatted(
                                window.accountId(),
                                window.statementId(),
                                window.from(),
                                window.through()))
                .collect(Collectors.joining("; "));
    timeline.saveDraftManualValue(profileId, year, CORE_SPENDING, core, note);
    timeline.saveDraftManualValue(profileId, year, DISCRETIONARY_SPENDING, discretionary, note);
  }

  static BigDecimal displayAmount(BigDecimal amount) {
    return amount.setScale(2, RoundingMode.HALF_UP);
  }

  private static boolean validSplitAmount(BigDecimal amount) {
    return amount.signum() >= 0 && amount.stripTrailingZeros().scale() <= 2;
  }
}
