package com.smartbox.investory.app.bank;

import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.integrations.bank.BankStatementLedger.CoverageWindow;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Totals;
import com.smartbox.investory.ui.retirement.simulation.IncompleteBankReviewReader;
import java.math.BigDecimal;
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
  private final Clock clock;

  public IncompleteBankReviewApprovals(
      JdbcTemplate jdbc, ObjectMapper json, AuthorizationService authorization, Clock clock) {
    this.jdbc = jdbc;
    this.json = json;
    this.authorization = authorization;
    this.clock = clock;
  }

  boolean hasIncompleteCoverage(
      int year, Map<Long, Integer> coverage, boolean hasVerifiedStatement) {
    return year < Year.now(clock).getValue()
        && hasVerifiedStatement
        && coverage.values().stream().anyMatch(days -> days < Year.of(year).length());
  }

  boolean hasCompleteCoverage(int year, Map<Long, Integer> coverage) {
    return year < Year.now(clock).getValue()
        && !coverage.isEmpty()
        && coverage.values().stream().allMatch(days -> days == Year.of(year).length());
  }

  boolean hasDraft(long profileId, int year) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
        SELECT EXISTS (SELECT 1 FROM investory.retirement_planning_years
                       WHERE portfolio_id = ? AND planning_year = ? AND status = 'DRAFT')
        """,
            Boolean.class,
            profileId,
            year));
  }

  void approve(long profileId, int year, String reason, Authentication actor, Evidence evidence) {
    if (!hasIncompleteCoverage(year, evidence.coverage(), !evidence.coverageWindows().isEmpty())) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY,
          "Approval requires a historical year with incomplete statement coverage");
    }
    if (reason.isBlank() || reason.length() > 500) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Enter an incomplete coverage reason (up to 500 characters)");
    }
    insert(profileId, year, reason, actor, evidence, false);
  }

  void approveComplete(
      long profileId, int year, String reason, Authentication actor, Evidence evidence) {
    if (!hasCompleteCoverage(year, evidence.coverage())) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY,
          "Complete approval requires a historical year with full expected statement coverage");
    }
    if (evidence.bookingClassifications().isEmpty()
        || evidence.bookingStatementIds().isEmpty()
        || evidence.bookedTotals().isEmpty()) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY, "Complete approval requires booked transactions");
    }
    if (evidence.unresolvedBookings() != 0
        || evidence.bookingClassifications().stream()
            .anyMatch(booking -> booking.kind() == Kind.REVIEW)) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY, "Resolve all booked transactions before approval");
    }
    if (evidence.normalizedTotals() == null) {
      throw new ResponseStatusException(
          HttpStatus.UNPROCESSABLE_ENTITY,
          "Complete approval requires available normalized totals");
    }
    if (reason == null || reason.isBlank() || reason.length() > 500) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Enter a complete approval reason (up to 500 characters)");
    }
    insert(profileId, year, reason, actor, evidence, true);
  }

  private void insert(
      long profileId,
      int year,
      String reason,
      Authentication actor,
      Evidence evidence,
      boolean complete) {
    int inserted =
        jdbc.update(
            """
        INSERT INTO investory.bank_review_incomplete_approval
            (portfolio_id, planning_year, approved_by, reason, evidence, complete)
        SELECT portfolio_id, planning_year, ?, ?, CAST(? AS jsonb), ?
        FROM investory.retirement_planning_years
        WHERE portfolio_id = ? AND planning_year = ? AND status = 'DRAFT'
        FOR UPDATE
        """,
            actor.getName(),
            reason,
            json.writeValueAsString(evidence),
            complete,
            profileId,
            year);
    if (inserted != 1) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Approval requires an open Planning draft");
    }
  }

  public List<Approval> history(long profileId, int year, Authentication viewer) {
    return authorization.canReadScoped(profileId, viewer)
        ? read(profileId, year, Integer.MAX_VALUE, true)
        : List.of();
  }

  @Override
  public Optional<Summary> latest(Long profileId, int year) {
    if (!authorization.canReadScoped(
        profileId, SecurityContextHolder.getContext().getAuthentication())) {
      return Optional.empty();
    }
    return read(profileId, year, 1, false).stream()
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

  private List<Approval> read(long profileId, int year, int limit, boolean includeComplete) {
    return jdbc.query(
        """
        SELECT revision, approved_at, approved_by, reason, evidence, complete
        FROM investory.bank_review_incomplete_approval
        WHERE portfolio_id = ? AND planning_year = ? AND (? OR NOT complete)
        ORDER BY revision DESC LIMIT ?
        """,
        (rs, index) ->
            new Approval(
                rs.getLong("revision"),
                rs.getTimestamp("approved_at").toInstant(),
                rs.getString("approved_by"),
                rs.getString("reason"),
                json.readValue(rs.getString("evidence"), Evidence.class),
                rs.getBoolean("complete")),
        profileId,
        year,
        includeComplete,
        limit);
  }

  public record Approval(
      long revision,
      Instant approvedAt,
      String approvedBy,
      String reason,
      Evidence evidence,
      boolean complete) {
    public Approval(
        long revision, Instant approvedAt, String approvedBy, String reason, Evidence evidence) {
      this(revision, approvedAt, approvedBy, reason, evidence, false);
    }
  }

  public record NormalizationExclusion(EntryId id, String reason, List<ExclusionSource> sources) {
    public NormalizationExclusion(EntryId id, String reason) {
      this(id, reason, List.of());
    }

    public NormalizationExclusion {
      sources = sources == null ? List.of() : List.copyOf(sources);
    }
  }

  public record ExclusionSource(EntryId id, String reason) {}

  public record BookingClassification(
      EntryId id,
      Kind kind,
      EntryId related,
      List<com.smartbox.investory.profile.application.AnnualBankCashFlows.Allocation> allocations) {
    public BookingClassification {
      allocations = allocations == null ? List.of() : List.copyOf(allocations);
    }
  }

  public record SpendingAssignment(
      EntryId id, Long categoryId, String categoryName, String treatment, Long ruleId) {}

  public record Evidence(
      Map<Long, Integer> coverage,
      int unresolvedBookings,
      Map<String, Totals> bookedTotals,
      String normalizedCurrency,
      Totals normalizedTotals,
      String normalizationUnavailable,
      Map<Kind, Long> classifications,
      List<Long> bookingStatementIds,
      List<CoverageWindow> coverageWindows,
      List<NormalizationExclusion> normalizationExclusions,
      List<BookingClassification> bookingClassifications,
      List<SpendingAssignment> spendingAssignments,
      BigDecimal approvedRecurringBaseline) {
    public Evidence(
        Map<Long, Integer> coverage,
        int unresolvedBookings,
        Map<String, Totals> bookedTotals,
        String normalizedCurrency,
        Totals normalizedTotals,
        String normalizationUnavailable,
        Map<Kind, Long> classifications,
        List<Long> bookingStatementIds,
        List<CoverageWindow> coverageWindows,
        List<NormalizationExclusion> normalizationExclusions,
        List<BookingClassification> bookingClassifications,
        List<SpendingAssignment> spendingAssignments) {
      this(
          coverage,
          unresolvedBookings,
          bookedTotals,
          normalizedCurrency,
          normalizedTotals,
          normalizationUnavailable,
          classifications,
          bookingStatementIds,
          coverageWindows,
          normalizationExclusions,
          bookingClassifications,
          spendingAssignments,
          null);
    }

    public Evidence(
        Map<Long, Integer> coverage,
        int unresolvedBookings,
        Map<String, Totals> bookedTotals,
        String normalizedCurrency,
        Totals normalizedTotals,
        String normalizationUnavailable,
        Map<Kind, Long> classifications,
        List<Long> bookingStatementIds,
        List<CoverageWindow> coverageWindows,
        List<NormalizationExclusion> normalizationExclusions) {
      this(
          coverage,
          unresolvedBookings,
          bookedTotals,
          normalizedCurrency,
          normalizedTotals,
          normalizationUnavailable,
          classifications,
          bookingStatementIds,
          coverageWindows,
          normalizationExclusions,
          List.of(),
          List.of());
    }

    public Evidence {
      coverage = Map.copyOf(coverage);
      bookedTotals = Map.copyOf(bookedTotals);
      classifications = Map.copyOf(classifications);
      bookingStatementIds = List.copyOf(bookingStatementIds);
      coverageWindows = List.copyOf(coverageWindows);
      normalizationExclusions =
          normalizationExclusions == null ? List.of() : List.copyOf(normalizationExclusions);
      bookingClassifications =
          bookingClassifications == null ? List.of() : List.copyOf(bookingClassifications);
      spendingAssignments =
          spendingAssignments == null ? List.of() : List.copyOf(spendingAssignments);
    }
  }
}
