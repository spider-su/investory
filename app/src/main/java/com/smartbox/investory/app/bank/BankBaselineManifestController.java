package com.smartbox.investory.app.bank;

import com.smartbox.investory.app.bank.BankBaselineManifest.Booking;
import com.smartbox.investory.app.bank.BankBaselineManifest.BookingChange;
import com.smartbox.investory.app.bank.BankBaselineManifest.Current;
import com.smartbox.investory.app.bank.BankBaselineManifest.Exclusion;
import com.smartbox.investory.app.bank.BankBaselineManifest.Manifest;
import com.smartbox.investory.app.bank.BankBaselineManifest.Reconciliation;
import com.smartbox.investory.app.bank.BankBaselineManifest.RefundChange;
import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/portfolios/{portfolioId}/annual-bank-review/baseline-manifests")
public class BankBaselineManifestController {
  private final AuthorizationService authorization;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final BankSpendingReview spending;
  private final BankStatementLedger ledger;

  BankBaselineManifestController(
      AuthorizationService authorization,
      JdbcTemplate jdbc,
      ObjectMapper json,
      BankStatementLedger ledger) {
    this.authorization = authorization;
    this.jdbc = jdbc;
    this.json = json;
    this.spending = new BankSpendingReview(jdbc);
    this.ledger = ledger;
  }

  @PostMapping("/dry-run")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Preview dryRun(
      @PathVariable long portfolioId, @RequestBody Manifest manifest, Authentication actor) {
    requireWrite(portfolioId, actor);
    return preview(portfolioId, manifest, digest(json.writeValueAsString(manifest)));
  }

  @PostMapping("/apply")
  @Transactional(isolation = Isolation.SERIALIZABLE)
  public Preview apply(
      @PathVariable long portfolioId, @RequestBody Apply request, Authentication actor) {
    requireWrite(portfolioId, actor);
    if (request.manifest() == null
        || request.previewSha256() == null
        || !request.previewSha256().matches("[a-f0-9]{64}")) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "A valid dry-run fingerprint is required");
    }
    Manifest manifest = request.manifest();
    String requestHash = digest(json.writeValueAsString(manifest));
    var previouslyApplied =
        jdbc.query(
            """
        SELECT request_sha256, preview_sha256, reconciliation::text
        FROM investory.bank_review_manifest_audit
        WHERE portfolio_id = ? AND manifest_id = ?
        """,
            (rs, row) -> new Audit(rs.getString(1), rs.getString(2), rs.getString(3)),
            portfolioId,
            manifest.id());
    if (!previouslyApplied.isEmpty()) {
      var existing = previouslyApplied.getFirst();
      if (!existing.requestSha256().equals(requestHash)
          || !existing.previewSha256().equals(request.previewSha256())) {
        throw new ResponseStatusException(
            HttpStatus.CONFLICT,
            "Manifest ID already applied with different content or fingerprint");
      }
      return new Preview(
          manifest.id(),
          existing.previewSha256(),
          json.readValue(existing.reconciliation(), Reconciliation.class),
          true);
    }
    var preview = preview(portfolioId, manifest, requestHash);
    if (!preview.previewSha256().equals(request.previewSha256())
        || !preview.reconciliation().conflicts().isEmpty()) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Review a fresh conflict-free dry run before applying");
    }
    preview
        .reconciliation()
        .groups()
        .forEach(
            group ->
                group
                    .before()
                    .forEach(
                        entry ->
                            BankReviewEvidence.saveDecision(
                                jdbc,
                                entry.current().id(),
                                new Decision(Kind.COMPENSATION, null))));
    preview
        .reconciliation()
        .refunds()
        .forEach(
            refund ->
                BankReviewEvidence.saveDecision(
                    jdbc, refund.refund().current().id(), refund.proposed()));
    jdbc.update(
        """
        INSERT INTO investory.bank_review_manifest_audit
            (portfolio_id, manifest_id, request_sha256, preview_sha256, applied_by, reconciliation)
        VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb))
        """,
        portfolioId,
        manifest.id(),
        requestHash,
        preview.previewSha256(),
        actor.getName(),
        json.writeValueAsString(preview.reconciliation()));
    return new Preview(manifest.id(), preview.previewSha256(), preview.reconciliation(), true);
  }

  private Preview preview(long portfolioId, Manifest manifest, String requestHash) {
    var decisions = BankReviewEvidence.decisions(portfolioId, jdbc);
    var assignments = spending.assignments(portfolioId);
    java.util.function.Function<Booking, Current> lookup =
        booking ->
            jdbc
                .query(
                    """
            SELECT s.id, t.source_ordinal,
                   e.statement_id IS NOT NULL AS excluded, e.reason
            FROM investory.bank_ledger_account a
            JOIN investory.bank_ledger_statement s ON s.account_id = a.id
            JOIN investory.bank_ledger_transaction t ON t.statement_id = s.id
            LEFT JOIN investory.bank_review_normalization_exclusion e
              ON e.statement_id = s.id AND e.source_ordinal = t.source_ordinal
            WHERE a.profile_id = ? AND a.external_account_id = ? AND a.currency = ?
              AND s.source_sha256 = ? AND t.source_ordinal = ? AND t.booking_date = ?
              AND t.signed_amount = ?
            """,
                    (rs, row) -> {
                      var id = new EntryId(rs.getLong("id"), rs.getInt("source_ordinal"));
                      return new Current(
                          id,
                          decisions.get(id),
                          assignments.get(id),
                          rs.getBoolean("excluded") ? new Exclusion(rs.getString("reason")) : null);
                    },
                    portfolioId,
                    booking.account(),
                    booking.currency(),
                    booking.statementSha256(),
                    booking.ordinal(),
                    booking.bookingDate(),
                    booking.signedAmount())
                .stream()
                .findFirst()
                .orElse(null);
    var reconciliation =
        BankBaselineManifest.reconcile(manifest.compensations(), lookup, decisions);
    var closed =
        jdbc.queryForList(
            """
        SELECT planning_year FROM investory.retirement_planning_years
        WHERE portfolio_id = ? AND status = 'CLOSED'
        """,
            Integer.class,
            portfolioId);
    var conflicts = new ArrayList<>(reconciliation.conflicts());
    manifest.compensations().stream()
        .flatMap(group -> group.bookings().stream())
        .map(Booking::bookingDate)
        .map(date -> date.getYear())
        .distinct()
        .sorted()
        .filter(closed::contains)
        .forEach(year -> conflicts.add("Planning year " + year + " is closed"));
    if (conflicts.isEmpty() && !reconciliation.groups().isEmpty())
      rejectUnlistedTransferChanges(portfolioId, reconciliation, decisions, conflicts);
    var refunds =
        reconcileRefunds(
            portfolioId, manifest, lookup, reconciliation, decisions, closed, conflicts);
    reconciliation = new Reconciliation(reconciliation.groups(), refunds, conflicts);
    String fingerprint =
        digest(portfolioId + ":" + requestHash + ":" + json.writeValueAsString(reconciliation));
    return new Preview(manifest.id(), fingerprint, reconciliation, false);
  }

  private List<RefundChange> reconcileRefunds(
      long portfolioId,
      Manifest manifest,
      java.util.function.Function<Booking, Current> lookup,
      Reconciliation compensation,
      Map<EntryId, Decision> decisions,
      List<Integer> closed,
      List<String> conflicts) {
    if (manifest.splitRefunds().isEmpty()) return List.of();
    var changes = new ArrayList<RefundChange>();
    var groupIds =
        compensation.groups().stream()
            .map(BankBaselineManifest.GroupChange::id)
            .collect(Collectors.toCollection(HashSet::new));
    var booked =
        compensation.groups().stream()
            .flatMap(group -> group.before().stream())
            .map(change -> change.current().id())
            .collect(Collectors.toCollection(HashSet::new));
    for (var split : manifest.splitRefunds()) {
      String prefix = split.id() + ": ";
      if (!groupIds.add(split.id())) conflicts.add(prefix + "duplicate action ID");
      var refund = lookup.apply(split.refund());
      if (refund == null) {
        conflicts.add(prefix + "refund does not match immutable statement evidence");
        continue;
      }
      if (!booked.add(refund.id()))
        conflicts.add(prefix + "booking already appears as a changed leg");
      if (refund.decision() != null && refund.decision().kind() == Kind.COMPENSATION) {
        conflicts.add(prefix + "refund is part of a confirmed compensation group");
      } else if ((refund.decision() != null || refund.assignment() != null) && !split.supersede()) {
        conflicts.add(prefix + "existing review; explicit supersession required");
      }
      var originals = new ArrayList<BookingChange>();
      var allocations = new HashMap<EntryId, java.math.BigDecimal>();
      for (var leg : split.allocations()) {
        var original = lookup.apply(leg.original());
        if (original == null) {
          conflicts.add(prefix + "original does not match immutable statement evidence");
          continue;
        }
        if (allocations.putIfAbsent(original.id(), leg.amount()) != null) {
          conflicts.add(prefix + "duplicate original");
        }
        originals.add(new BookingChange(leg.original(), original));
      }
      changes.add(
          new RefundChange(
              split.id(),
              split.evidence(),
              new BookingChange(split.refund(), refund),
              List.copyOf(originals),
              Decision.split(Kind.REFUND, allocations)));
    }
    if (!conflicts.isEmpty()) return List.copyOf(changes);
    var after = new HashMap<>(decisions);
    compensation
        .groups()
        .forEach(
            group ->
                group
                    .before()
                    .forEach(
                        entry ->
                            after.put(
                                entry.current().id(), new Decision(Kind.COMPENSATION, null))));
    changes.forEach(change -> after.put(change.refund().current().id(), change.proposed()));
    var rows =
        ledger.transactions(
            portfolioId, java.time.LocalDate.of(1, 1, 1), java.time.LocalDate.of(9999, 12, 31));
    var accounts = ledger.accounts(portfolioId);
    int firstRefundYear = changes.getFirst().refund().booking().bookingDate().getYear();
    // Adjustment caps are tracked across all source years, independent of the report window.
    var prior = BankReviewEvidence.report(firstRefundYear, rows, decisions, accounts, Map.of());
    var projected = BankReviewEvidence.report(firstRefundYear, rows, after, accounts, Map.of());
    var selected =
        changes.stream().map(change -> change.refund().current().id()).collect(Collectors.toSet());
    var linked = new HashSet<>(prior.linkedBookings(selected));
    linked.addAll(projected.linkedBookings(selected));
    if (rows.stream()
        .anyMatch(
            row ->
                linked.contains(new EntryId(row.statementId(), row.sourceOrdinal()))
                    && closed.contains(row.transaction().bookingDate().getYear()))) {
      conflicts.add("A split refund changes a linked group in a closed planning year");
    }
    var existingExclusions =
        jdbc.queryForList(
            """
        SELECT e.statement_id, e.source_ordinal
        FROM investory.bank_review_normalization_exclusion e
        JOIN investory.bank_ledger_statement s ON s.id = e.statement_id
        JOIN investory.bank_ledger_account a ON a.id = s.account_id
        WHERE a.profile_id = ?
        """,
            portfolioId);
    if (existingExclusions.stream()
        .anyMatch(
            row ->
                linked.contains(
                    new EntryId(
                        (Long) row.get("statement_id"), (Integer) row.get("source_ordinal"))))) {
      conflicts.add("A split refund would change a manually excluded normalization group");
    }
    for (var change : changes) {
      if (!projected.adjustmentAllocations().containsKey(change.refund().current().id())) {
        conflicts.add(
            change.id()
                + ": allocations must balance, match currency and respect earlier spending and remaining caps");
      }
    }
    prior
        .adjustmentAllocations()
        .forEach(
            (id, allocations) -> {
              if (!booked.contains(id)
                  && !allocations.equals(projected.adjustmentAllocations().get(id))) {
                conflicts.add(
                    "Manifest would invalidate an existing adjustment "
                        + id.statementId()
                        + ":"
                        + id.sourceOrdinal());
              }
            });
    rejectUnlistedAdjustmentTransferChanges(portfolioId, changes, decisions, after, conflicts);
    return List.copyOf(changes);
  }

  private void rejectUnlistedAdjustmentTransferChanges(
      long portfolioId,
      List<RefundChange> changes,
      Map<EntryId, Decision> before,
      Map<EntryId, Decision> after,
      List<String> conflicts) {
    var dates =
        changes.stream().map(change -> change.refund().booking().bookingDate()).sorted().toList();
    var affected =
        changes.stream().map(change -> change.refund().current().id()).collect(Collectors.toSet());
    rejectUnlistedTransferChanges(portfolioId, affected, dates, before, after, conflicts);
  }

  private void rejectUnlistedTransferChanges(
      long portfolioId,
      Reconciliation report,
      Map<EntryId, Decision> decisions,
      List<String> conflicts) {
    var legs = report.groups().stream().flatMap(group -> group.before().stream()).toList();
    var affected = legs.stream().map(leg -> leg.current().id()).collect(Collectors.toSet());
    var dates = legs.stream().map(leg -> leg.booking().bookingDate()).sorted().toList();
    var after = new HashMap<>(decisions);
    affected.forEach(id -> after.put(id, new Decision(Kind.COMPENSATION, null)));
    rejectUnlistedTransferChanges(portfolioId, affected, dates, decisions, after, conflicts);
  }

  private void rejectUnlistedTransferChanges(
      long portfolioId,
      java.util.Set<EntryId> affected,
      List<java.time.LocalDate> dates,
      Map<EntryId, Decision> decisions,
      Map<EntryId, Decision> after,
      List<String> conflicts) {
    var accounts = ledger.accounts(portfolioId);
    var rows =
        ledger.transactions(
            portfolioId, dates.getFirst().minusDays(6), dates.getLast().plusDays(6));
    var years =
        dates.stream()
            .flatMapToInt(
                date ->
                    java.util.stream.IntStream.of(
                        date.minusDays(3).getYear(), date.plusDays(3).getYear()))
            .distinct()
            .sorted()
            .toArray();
    for (int year : years) {
      var was = BankReviewEvidence.report(year, rows, decisions, accounts, Map.of());
      var next = BankReviewEvidence.report(year, rows, after, accounts, Map.of());
      var prior =
          was.bookings().stream()
              .collect(Collectors.toMap(row -> row.entry().id(), row -> row.kind()));
      for (var booking : next.bookings()) {
        var id = booking.entry().id();
        var beforeKind = prior.get(id);
        if (!affected.contains(id)
            && beforeKind != booking.kind()
            && (beforeKind == Kind.OWNED_TRANSFER || booking.kind() == Kind.OWNED_TRANSFER)) {
          conflicts.add(
              "Manifest would change automatic matching for unlisted booking "
                  + id.statementId()
                  + ":"
                  + id.sourceOrdinal());
        }
      }
    }
  }

  private void requireWrite(long portfolioId, Authentication actor) {
    if (actor == null || !authorization.canWriteScoped(portfolioId, actor)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
  }

  private static String digest(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  public record Apply(Manifest manifest, String previewSha256) {}

  public record Preview(
      String manifestId, String previewSha256, Reconciliation reconciliation, boolean applied) {}

  private record Audit(String requestSha256, String previewSha256, String reconciliation) {}
}
