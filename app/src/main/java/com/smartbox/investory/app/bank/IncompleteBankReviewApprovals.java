package com.smartbox.investory.app.bank;

import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Totals;
import com.smartbox.investory.retirement.api.RetirementTimelineApi;
import com.smartbox.investory.retirement.api.model.PlanningYearStatus;
import com.smartbox.investory.ui.retirement.simulation.IncompleteBankReviewReader;
import java.time.Clock;
import java.time.Instant;
import java.time.Year;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
public class IncompleteBankReviewApprovals implements IncompleteBankReviewReader {
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final AuthorizationService authorization;
  private final RetirementTimelineApi timeline;
  private final Clock clock;

  public IncompleteBankReviewApprovals(
      JdbcTemplate jdbc,
      ObjectMapper json,
      AuthorizationService authorization,
      RetirementTimelineApi timeline,
      Clock clock) {
    this.jdbc = jdbc;
    this.json = json;
    this.authorization = authorization;
    this.timeline = timeline;
    this.clock = clock;
  }

  boolean canApprove(int year, Map<Long, Integer> coverage) {
    return year < Year.now(clock).getValue()
        && coverage.values().stream().anyMatch(days -> days > 0);
  }

  void approve(long profileId, int year, String reason, Authentication actor, Evidence evidence) {
    if (!canApprove(year, evidence.coverage())) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY,
          "Approval requires a historical year with statement evidence");
    }
    if (reason.isBlank() || reason.length() > 500) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Enter an incomplete coverage reason (up to 500 characters)");
    }
    if (timeline.createHistoricalDraft(profileId, year).status() != PlanningYearStatus.DRAFT) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Reopen this Planning year first");
    }
    int inserted =
        jdbc.update(
            """
        INSERT INTO investory.bank_review_incomplete_approval
            (portfolio_id, planning_year, approved_by, reason, evidence)
        SELECT portfolio_id, planning_year, ?, ?, CAST(? AS jsonb)
        FROM investory.retirement_planning_years
        WHERE portfolio_id = ? AND planning_year = ? AND status = 'DRAFT'
        FOR UPDATE
        """,
            actor.getName(),
            reason,
            json.writeValueAsString(evidence),
            profileId,
            year);
    if (inserted != 1) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Approval requires an open Planning draft");
    }
  }

  public List<Approval> history(long profileId, int year, Authentication viewer) {
    return authorization.canReadScoped(profileId, viewer)
        ? read(profileId, year, Integer.MAX_VALUE)
        : List.of();
  }

  @Override
  public Optional<Summary> latest(Long profileId, int year) {
    if (!authorization.canReadScoped(
        profileId, SecurityContextHolder.getContext().getAuthentication())) {
      return Optional.empty();
    }
    return read(profileId, year, 1).stream()
        .findFirst()
        .map(
            approval -> {
              var evidence = approval.evidence();
              int fullYear = Year.of(year).length();
              int fullyCovered =
                  (int)
                      evidence.coverage().values().stream()
                          .filter(days -> days == fullYear)
                          .count();
              return new Summary(
                  approval.revision(),
                  approval.reason(),
                  fullyCovered,
                  evidence.coverage().size(),
                  evidence.unresolvedBookings());
            });
  }

  private List<Approval> read(long profileId, int year, int limit) {
    return jdbc.query(
        """
        SELECT revision, approved_at, approved_by, reason, evidence
        FROM investory.bank_review_incomplete_approval
        WHERE portfolio_id = ? AND planning_year = ?
        ORDER BY revision DESC LIMIT ?
        """,
        (rs, index) ->
            new Approval(
                rs.getLong("revision"),
                rs.getTimestamp("approved_at").toInstant(),
                rs.getString("approved_by"),
                rs.getString("reason"),
                json.readValue(rs.getString("evidence"), Evidence.class)),
        profileId,
        year,
        limit);
  }

  public record Approval(
      long revision, Instant approvedAt, String approvedBy, String reason, Evidence evidence) {}

  public record Evidence(
      Map<Long, Integer> coverage,
      int unresolvedBookings,
      Map<String, Totals> bookedTotals,
      String normalizedCurrency,
      Totals normalizedTotals,
      String normalizationUnavailable,
      Map<Kind, Long> classifications,
      List<Long> bookingStatementIds) {
    public Evidence {
      coverage = Map.copyOf(coverage);
      bookedTotals = Map.copyOf(bookedTotals);
      classifications = Map.copyOf(classifications);
      bookingStatementIds = List.copyOf(bookingStatementIds);
    }
  }
}
