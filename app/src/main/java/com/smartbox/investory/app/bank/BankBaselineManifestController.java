package com.smartbox.investory.app.bank;

import com.smartbox.investory.app.bank.BankBaselineManifest.Booking;
import com.smartbox.investory.app.bank.BankBaselineManifest.BookingChange;
import com.smartbox.investory.app.bank.BankBaselineManifest.Current;
import com.smartbox.investory.app.bank.BankBaselineManifest.Exclusion;
import com.smartbox.investory.app.bank.BankBaselineManifest.Manifest;
import com.smartbox.investory.app.bank.BankBaselineManifest.Reconciliation;
import com.smartbox.investory.app.bank.BankBaselineManifest.RefundChange;
import com.smartbox.investory.app.bank.BankBaselineManifest.ReviewChange;
import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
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
            refund -> {
              var current = refund.refund().current();
              var updates = new java.util.LinkedHashMap<EntryId, Decision>();
              refund.projectDecisions(updates);
              updates.forEach(
                  (id, decision) -> BankReviewEvidence.saveDecision(jdbc, id, decision));
              if (refund.cancellationReason() != null && current.exclusion() == null) {
                jdbc.update(
                    """
                    INSERT INTO investory.bank_review_normalization_exclusion
                        (statement_id, source_ordinal, reason)
                    VALUES (?, ?, ?)
                    """,
                    current.id().statementId(),
                    current.id().sourceOrdinal(),
                    refund.cancellationReason());
              }
            });
    preview.reconciliation().reviews().forEach(review -> applyReview(portfolioId, review));
    preview
        .reconciliation()
        .externalRentalCash()
        .forEach(change -> BankRentalCoverage.save(jdbc, portfolioId, change.proposed()));
    preview.reconciliation().annualTravelEstimates().stream()
        .filter(change -> !change.proposed().equals(change.before()))
        .forEach(
            change -> BankAnnualExtraEstimate.save(jdbc, portfolioId, change.proposed().item()));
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
            SELECT t.statement_id AS id, t.source_ordinal,
                   e.statement_id IS NOT NULL AS excluded, e.reason
            FROM investory.bank_ledger_account a
            JOIN investory.bank_ledger_statement s ON s.account_id = a.id
            JOIN LATERAL (
                SELECT s.id AS statement_id, source.source_ordinal
                FROM investory.bank_ledger_transaction source
                WHERE source.statement_id = s.id AND source.source_ordinal = ?
                UNION ALL
                SELECT duplicate.canonical_statement_id, duplicate.canonical_source_ordinal
                FROM investory.bank_ledger_duplicate_booking duplicate
                WHERE duplicate.statement_id = s.id AND duplicate.source_ordinal = ?
            ) booking ON true
            JOIN investory.bank_ledger_transaction t
              ON t.statement_id = booking.statement_id AND t.source_ordinal = booking.source_ordinal
            LEFT JOIN investory.bank_review_normalization_exclusion e
              ON e.statement_id = t.statement_id AND e.source_ordinal = t.source_ordinal
            WHERE a.profile_id = ? AND a.external_account_id = ? AND a.currency = ?
              AND s.source_sha256 = ? AND t.booking_date = ?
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
                    booking.ordinal(),
                    booking.ordinal(),
                    portfolioId,
                    booking.account(),
                    booking.currency(),
                    booking.statementSha256(),
                    booking.bookingDate(),
                    booking.signedAmount())
                .stream()
                .findFirst()
                .orElse(null);
    var reconciliation =
        BankBaselineManifest.reconcile(manifest.compensations(), lookup, decisions);
    var closed = BankReviewEvidence.closedYears(portfolioId, jdbc);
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
    var reviews =
        reconcileReviews(
            portfolioId, manifest, lookup, reconciliation, refunds, decisions, closed, conflicts);
    var external =
        reconcileExternalRentalCash(
            portfolioId, manifest, lookup, reconciliation, refunds, reviews, closed, conflicts);
    var estimates = reconcileAnnualTravelEstimates(portfolioId, manifest, closed, conflicts);
    reconciliation =
        new Reconciliation(
            reconciliation.groups(), refunds, reviews, external, estimates, conflicts);
    String fingerprint =
        digest(portfolioId + ":" + requestHash + ":" + json.writeValueAsString(reconciliation));
    return new Preview(manifest.id(), fingerprint, reconciliation, false);
  }

  private List<BankAnnualExtraEstimate.Change> reconcileAnnualTravelEstimates(
      long portfolioId, Manifest manifest, List<Integer> closed, List<String> conflicts) {
    var changes = new ArrayList<BankAnnualExtraEstimate.Change>();
    var years = new HashSet<Integer>();
    for (var action : manifest.annualTravelEstimates()) {
      var item = action.item();
      var year = java.time.Year.of(item.year());
      String prefix = "Annual travel estimate " + year + ": ";
      if (!years.add(item.year())) {
        conflicts.add(prefix + "duplicate estimate year");
        continue;
      }
      if (closed.contains(item.year())) conflicts.add(prefix + "planning year is closed");
      var from = year.atDay(1);
      var through = year.atDay(year.length());
      var coverage = ledger.statementCoverage(portfolioId, from, through);
      if (item.sourceAccountId() != null && !coverage.containsKey(item.sourceAccountId())) {
        conflicts.add(prefix + "source account is not registered in this portfolio");
        continue;
      }
      var rows = ledger.transactions(portfolioId, from, through);
      var before =
          BankAnnualExtraEstimate.read(jdbc, portfolioId, item.year(), coverage, rows).orElse(null);
      var proposed = BankAnnualExtraEstimate.observe(item, coverage, rows);
      if (before != null
          && before.item().sourceAccountId() != null
          && !before.item().sourceAccountId().equals(item.sourceAccountId())) {
        if (before.covered()) {
          conflicts.add(prefix + "the existing source has verified coverage or bookings");
        } else if (item.sourceAccountId() == null
            && before.item().evidence().strip().equalsIgnoreCase(item.evidence().strip())) {
          conflicts.add(prefix + "removing the source requires fresh off-account evidence");
        }
      }
      if (before != null && !before.equals(proposed) && !action.supersedeManual()) {
        conflicts.add(prefix + "existing estimate requires explicit supersession");
      }
      changes.add(new BankAnnualExtraEstimate.Change(before, proposed));
    }
    return List.copyOf(changes);
  }

  private List<BankRentalCoverage.Change> reconcileExternalRentalCash(
      long portfolioId,
      Manifest manifest,
      Function<Booking, Current> lookup,
      Reconciliation compensation,
      List<RefundChange> refunds,
      List<ReviewChange> reviews,
      List<Integer> closed,
      List<String> conflicts) {
    var mixedChanged =
        reviews.stream()
            .filter(
                change -> change.proposed().changesDecision(change.before().current().decision()))
            .filter(
                change ->
                    change.proposed().kind() == Kind.MIXED_RENTAL_RECEIPT
                        || change.before().current().decision() != null
                            && change.before().current().decision().kind()
                                == Kind.MIXED_RENTAL_RECEIPT)
            .collect(
                Collectors.toMap(
                    change -> change.before().current().id(),
                    ReviewChange::proposed,
                    (first, ignored) -> first));
    if (manifest.externalRentalCash().isEmpty() && mixedChanged.isEmpty()) return List.of();
    var changes = new ArrayList<BankRentalCoverage.Change>();
    var blocked = new HashSet<EntryId>();
    compensation
        .groups()
        .forEach(group -> group.before().forEach(entry -> blocked.add(entry.current().id())));
    refunds.forEach(refund -> blocked.add(refund.refund().current().id()));
    var projected =
        reviews.stream()
            .collect(
                Collectors.toMap(
                    change -> change.before().current().id(),
                    ReviewChange::proposed,
                    (first, ignored) -> first));
    var existing = new HashMap<BankRentalCoverage.Key, BankRentalCoverage.Stored>();
    var taken = new HashMap<EntryId, BankRentalCoverage.Key>();
    var explicitUnlinks =
        manifest.externalRentalCash().stream()
            .filter(action -> action.supersedeManual() && action.item().coveredBy() == null)
            .map(action -> action.item().key())
            .collect(Collectors.toSet());
    for (var row : BankRentalCoverage.readAll(jdbc, portfolioId)) {
      var item = row.item();
      var key = item.key();
      existing.put(key, row);
      if (row.bookingId() == null) continue;
      taken.put(row.bookingId(), key);
      var change = mixedChanged.get(row.bookingId());
      if (change != null
          && !BankRentalCoverage.matches(item, item.coveredBy(), change.nextDecision(), null)
          && (closed.contains(item.month().getYear()) || !explicitUnlinks.contains(key))) {
        conflicts.add(
            change.id()
                + ": changing the booking would invalidate existing external "
                + "rental coverage for "
                + item.month()
                + "; explicitly unlink open-year coverage first");
      }
    }
    var seen = new HashSet<BankRentalCoverage.Key>();
    for (var action : manifest.externalRentalCash()) {
      var item = action.item();
      var key = item.key();
      String label = "External rental cash " + key + ": ";
      if (closed.contains(item.month().getYear())
          || !BankReviewEvidence.rentalAvailable(jdbc, portfolioId, item.holdingId())
          || !seen.add(key)) {
        conflicts.add(label + "year is closed, holding is unavailable, or item is duplicated");
        continue;
      }
      Current coverage = null;
      if (item.coveredBy() != null) {
        coverage = lookup.apply(item.coveredBy());
        if (coverage == null
            || blocked.contains(coverage.id())
            || (taken.containsKey(coverage.id()) && !key.equals(taken.get(coverage.id())))) {
          conflicts.add(
              label
                  + "coverage booking is unavailable, changed by another action, or already linked");
          continue;
        }
        var review = projected.get(coverage.id());
        var decision =
            review != null && review.changesDecision(coverage.decision())
                ? review.nextDecision()
                : coverage.decision();
        var assignment = coverage.assignment();
        if (review != null && review.assignment() != null) {
          var proposed = review.assignment();
          assignment =
              new BankSpendingReview.Assignment(proposed.categoryId(), proposed.treatment(), null);
        }
        if (!BankRentalCoverage.matches(item, item.coveredBy(), decision, assignment)) {
          conflicts.add(label + "coverage requires a matching manual booking decision");
          continue;
        }
      }
      var before = existing.get(key);
      var proposed = new BankRentalCoverage.Stored(item, coverage == null ? null : coverage.id());
      if (before != null
          && !BankRentalCoverage.unchanged(before, proposed)
          && !action.supersedeManual()) {
        conflicts.add(label + "existing evidence requires explicit supersession");
      } else {
        if (coverage != null) taken.put(coverage.id(), key);
        changes.add(new BankRentalCoverage.Change(before, proposed, coverage));
      }
    }
    return changes;
  }

  private void applyReview(long portfolioId, ReviewChange change) {
    var action = change.proposed();
    var current = change.before().current();
    var id = current.id();
    if (action.changesDecision(current.decision())) {
      BankReviewEvidence.saveDecision(jdbc, id, action.nextDecision());
      if (action.kind() == Kind.CASH_WITHDRAWAL
          && current.decision() != null
          && current.decision().kind() == Kind.ESTIMATED_WITHDRAWAL) {
        spending.assign(portfolioId, List.of(id), null, null);
      }
    }
    if (action.assignment() != null) {
      var existing = current.assignment();
      var requested = action.assignment();
      if (existing == null
          || !java.util.Objects.equals(requested.categoryId(), existing.categoryId())
          || requested.treatment() != existing.treatment()) {
        spending.assign(portfolioId, List.of(id), requested.categoryId(), requested.treatment());
      }
    }
    if (action.normalization() != null) {
      if (action.normalization().excluded()) {
        jdbc.update(
            """
            INSERT INTO investory.bank_review_normalization_exclusion (statement_id, source_ordinal, reason)
            VALUES (?, ?, ?)
            ON CONFLICT (statement_id, source_ordinal) DO UPDATE SET reason = excluded.reason
            """,
            id.statementId(),
            id.sourceOrdinal(),
            action.normalization().reason());
      } else {
        jdbc.update(
            """
            DELETE FROM investory.bank_review_normalization_exclusion
            WHERE statement_id = ? AND source_ordinal = ?
            """,
            id.statementId(),
            id.sourceOrdinal());
      }
    }
  }

  private static final Pattern REVOLUT_CARD_TITLE =
      Pattern.compile(
          "Revolut(?:\\*\\*[0-9]{4}\\*\\h+/[\\p{L}\\p{M}][\\p{L}\\p{M} .'-]*"
              + "\\h+DATA TRANSAKCJI:\\h+[0-9]{4}-[0-9]{2}-[0-9]{2})?",
          Pattern.CASE_INSENSITIVE);

  private static boolean validCardEstimate(
      BankStatementLedger.LedgerTransaction row,
      long destinationId,
      List<BankStatementLedger.Account> accounts) {
    if (row == null || row.accountId() == destinationId) return false;
    var booking = row.transaction();
    return booking.amount().signum() < 0
        && BankReviewEvidence.missingCardCounterparty(row)
        && row.title() != null
        && REVOLUT_CARD_TITLE.matcher(row.title().strip()).matches()
        && booking.remittanceInformation() != null
        && "ZAKUP PRZY U\u017bYCIU KARTY".equalsIgnoreCase(booking.remittanceInformation().strip())
        && accounts.stream()
            .anyMatch(
                account -> account.id() == row.accountId() && BankReviewEvidence.owned(account))
        && accounts.stream()
            .anyMatch(
                account ->
                    account.id() == destinationId
                        && BankReviewEvidence.householdEstimateDestination(account));
  }

  private static final String TITLE_NUMBER =
      "[0-9]+(?:[ \\u00a0\\u202f][0-9]{3})*(?:[,.][0-9]{1,12})?";
  private static final Pattern TITLE_AMOUNT =
      Pattern.compile("(?<![\\p{L}\\d.,/\\-])[-\\u2212]?" + TITLE_NUMBER + "(?![\\p{L}\\d.,/\\-])");
  private static final Pattern UNPRICED_RENT_LABEL =
      Pattern.compile(
          "Rent(?:\\h+payment)?|Payment\\h+for\\h+the\\h+apartment|Czynsz",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern DAY_MONTH =
      Pattern.compile("(?:0?[1-9]|[12][0-9]|3[01])\\.(?:0?[1-9]|1[0-2])");

  static boolean titleStatesSplit(
      String title, String currency, BigDecimal rent, BigDecimal reimbursement) {
    if (title == null) return false;
    var currencyMarker = "PLN".equals(currency) ? "(?:PLN|z\\u0142|zl)" : Pattern.quote(currency);
    var currencySuffix = Pattern.compile("(?iu)^[\\s\\p{Zs}]*" + currencyMarker + "(?!\\p{L})");
    var tokens = TITLE_AMOUNT.matcher(title).results().toList();
    var monetary = new ArrayList<BigDecimal>();
    for (int index = 0; index < tokens.size(); index++) {
      var token = tokens.get(index);
      boolean currencyMarked = currencySuffix.matcher(title.substring(token.end())).find();
      if (!currencyMarked && DAY_MONTH.matcher(token.group()).matches()) continue;
      var amount = titleAmount(token.group());
      if (index > 0) {
        var previous = tokens.get(index - 1);
        if (title.substring(previous.end(), token.start()).strip().equals("+")
            && !DAY_MONTH.matcher(previous.group()).matches()) {
          var first = titleAmount(previous.group());
          if (first.compareTo(rent) == 0 && amount.compareTo(reimbursement) == 0
              || first.compareTo(reimbursement) == 0 && amount.compareTo(rent) == 0) {
            return true;
          }
        }
      }
      if (amount.scale() > 0 || currencyMarked) {
        monetary.add(amount);
      }
    }
    return (monetary.stream().filter(amount -> amount.compareTo(rent) == 0).count()
                >= (rent.compareTo(reimbursement) == 0 ? 2 : 1)
            && monetary.stream().anyMatch(amount -> amount.compareTo(reimbursement) == 0))
        || titleItemizesReimbursement(title, currencyMarker, reimbursement);
  }

  private static boolean titleItemizesReimbursement(
      String title, String currencyMarker, BigDecimal reimbursement) {
    var clauses = title.split("\\+", -1);
    if (clauses.length < 3 || !UNPRICED_RENT_LABEL.matcher(clauses[0].strip()).matches()) {
      return false;
    }
    var cost =
        Pattern.compile(
            "(?iu)("
                + TITLE_NUMBER
                + ")[\\s\\p{Zs}]*"
                + currencyMarker
                + "[\\s\\p{Zs}]+(\\p{L}[\\p{L}\\p{M}\\p{Zs} ]*)");
    var labels = new HashSet<String>();
    var total = BigDecimal.ZERO;
    for (int index = 1; index < clauses.length; index++) {
      var clause = cost.matcher(clauses[index].strip());
      if (!clause.matches()
          || !labels.add(clause.group(2).replaceAll("\\p{Zs}+", " ").toLowerCase(Locale.ROOT))) {
        return false;
      }
      var amount = titleAmount(clause.group(1));
      if (amount.signum() <= 0) return false;
      total = total.add(amount);
    }
    return total.compareTo(reimbursement) == 0;
  }

  private static BigDecimal titleAmount(String token) {
    return new BigDecimal(
        token.replaceAll("[ \\u00a0\\u202f]", "").replace('\u2212', '-').replace(',', '.'));
  }

  private List<ReviewChange> reconcileReviews(
      long portfolioId,
      Manifest manifest,
      java.util.function.Function<Booking, Current> lookup,
      Reconciliation compensation,
      List<RefundChange> refunds,
      Map<EntryId, Decision> decisions,
      List<Integer> closed,
      List<String> conflicts) {
    if (manifest.reviewActions().isEmpty()) return List.of();
    var changes = new ArrayList<ReviewChange>();
    var actionIds = new HashSet<String>();
    var occupied = new HashSet<EntryId>();
    compensation
        .groups()
        .forEach(
            group -> {
              actionIds.add(group.id());
              group.before().forEach(leg -> occupied.add(leg.current().id()));
            });
    refunds.forEach(
        refund -> {
          actionIds.add(refund.id());
          occupied.add(refund.refund().current().id());
          if (refund.cancellationReason() != null) {
            refund.originals().forEach(original -> occupied.add(original.current().id()));
          }
        });
    var categories =
        spending.categories(portfolioId).stream()
            .map(BankSpendingReview.Category::id)
            .collect(Collectors.toSet());
    var after = new HashMap<>(decisions);
    compensation
        .groups()
        .forEach(
            group ->
                group
                    .before()
                    .forEach(
                        leg ->
                            after.put(leg.current().id(), new Decision(Kind.COMPENSATION, null))));
    refunds.forEach(refund -> refund.projectDecisions(after));
    var dates = new ArrayList<java.time.LocalDate>();
    for (var action : manifest.reviewActions()) {
      String prefix = action.id() + ": ";
      if (!actionIds.add(action.id())) conflicts.add(prefix + "duplicate action ID");
      var current = lookup.apply(action.booking());
      if (current == null) {
        conflicts.add(prefix + "booking does not match immutable statement evidence");
        continue;
      }
      if (!occupied.add(current.id()))
        conflicts.add(prefix + "booking appears in multiple changes");
      if (closed.contains(action.booking().bookingDate().getYear()))
        conflicts.add(prefix + "planning year is closed");
      if (action.rentalAssetId() != null
          && !BankReviewEvidence.rentalAvailable(jdbc, portfolioId, action.rentalAssetId()))
        conflicts.add(prefix + "rental holding is not available in this portfolio");
      if (action.rentalSplit() != null
          && action.rentalSplit().reimbursementAssetId() != null
          && !BankReviewEvidence.rentalAvailable(
              jdbc, portfolioId, action.rentalSplit().reimbursementAssetId())) {
        conflicts.add(prefix + "reimbursement holding is not available in this portfolio");
      }
      if (action.assignment() != null
          && action.assignment().categoryId() != null
          && !categories.contains(action.assignment().categoryId())) {
        conflicts.add(prefix + "spending category is not available in this portfolio");
      }
      changes.add(BankBaselineManifest.reconcileReviewAction(action, current, conflicts));
      if (action.changesDecision(current.decision())) {
        after.put(current.id(), action.nextDecision());
        dates.add(action.booking().bookingDate());
      }
    }
    if (!conflicts.isEmpty()) return List.copyOf(changes);
    var rows =
        ledger.transactions(
            portfolioId, java.time.LocalDate.of(1, 1, 1), java.time.LocalDate.of(9999, 12, 31));
    var yearById =
        rows.stream()
            .collect(
                Collectors.toMap(
                    row -> new EntryId(row.statementId(), row.sourceOrdinal()),
                    row -> row.transaction().bookingDate().getYear()));
    var accounts = ledger.accounts(portfolioId);
    var evidenceIds =
        changes.stream()
            .filter(
                change ->
                    change.proposed().estimateCoverageAccountId() != null
                        || change.proposed().rentalSplit() != null)
            .map(change -> change.before().current().id())
            .collect(Collectors.toSet());
    var evidenceRows =
        rows.stream()
            .filter(
                row -> evidenceIds.contains(new EntryId(row.statementId(), row.sourceOrdinal())))
            .collect(
                Collectors.toMap(
                    row -> new EntryId(row.statementId(), row.sourceOrdinal()), row -> row));
    var years =
        changes.stream()
            .collect(
                Collectors.groupingBy(change -> change.before().booking().bookingDate().getYear()));
    var replacedRefunds =
        refunds.stream().map(refund -> refund.refund().current().id()).collect(Collectors.toSet());
    for (var entry : years.entrySet()) {
      int year = entry.getKey();
      var period = java.time.Year.of(year);
      var coverage =
          ledger.statementCoverage(portfolioId, period.atDay(1), period.atDay(period.length()));
      var prior = BankReviewEvidence.report(year, rows, decisions, accounts, coverage);
      var projected = BankReviewEvidence.report(year, rows, after, accounts, coverage);
      var previousKinds = kinds(prior);
      var nextKinds = kinds(projected);
      for (var change : entry.getValue()) {
        var action = change.proposed();
        var id = change.before().current().id();
        String prefix = action.id() + ": ";
        var nextKind = nextKinds.get(id);
        if (action.estimateCoverageAccountId() != null
            && !validCardEstimate(
                evidenceRows.get(id), action.estimateCoverageAccountId(), accounts)) {
          conflicts.add(
              prefix
                  + "card estimate requires an outgoing Revolut card booking without a "
                  + "recorded counterparty and a distinct owned everyday-spending destination");
        }
        if (action.rentalSplit() != null) {
          var source = evidenceRows.get(id);
          var split = action.rentalSplit();
          if (source == null
              || !titleStatesSplit(
                  source.title(), action.booking().currency(),
                  split.rentAmount(), split.reimbursementAmount())) {
            conflicts.add(prefix + "the immutable booking title must establish the split amounts");
          }
        }
        if (action.kind() != null
            && (action.kind() != nextKind || previousKinds.get(id) == Kind.OWNED_TRANSFER)) {
          conflicts.add(prefix + "booking does not qualify for the requested classification");
        }
        if (action.assignment() != null
            && nextKind != Kind.SPENDING
            && nextKind != Kind.CATEGORY_REIMBURSEMENT
            && (nextKind == null || !nextKind.estimated())) {
          conflicts.add(
              prefix + "household treatment applies only to spending or an eligible estimate");
        }
        if (nextKind == Kind.CATEGORY_REIMBURSEMENT
            && action.assignment() != null
            && (action.assignment().categoryId() == null
                || action.assignment().treatment()
                    == BankSpendingReview.Treatment.OUTSIDE_BUDGET)) {
          conflicts.add(
              prefix + "category reimbursement requires a recurring or annual-extra category");
        }
        if (nextKind == Kind.ESTIMATED_WITHDRAWAL) {
          var priorAssignment = change.before().current().assignment();
          var proposed = action.assignment();
          var category =
              proposed != null
                  ? proposed.categoryId()
                  : priorAssignment == null ? null : priorAssignment.categoryId();
          var treatment =
              proposed != null
                  ? proposed.treatment()
                  : priorAssignment == null ? null : priorAssignment.treatment();
          if (category == null
              || !categories.contains(category)
              || (treatment != BankSpendingReview.Treatment.RECURRING
                  && treatment != BankSpendingReview.Treatment.ANNUAL_EXTRA)) {
            conflicts.add(
                prefix
                    + "withdrawal estimate requires a confirmed recurring or annual-extra category");
          }
        }
        if (previousKinds.get(id) == Kind.ESTIMATED_WITHDRAWAL
            && nextKind != Kind.ESTIMATED_WITHDRAWAL
            && nextKind != Kind.CASH_WITHDRAWAL) {
          conflicts.add(
              prefix + "replace withdrawal estimates with cash movement, not booked spending");
        }
        if (action.normalization() != null
            && projected.linkedBookings(java.util.Set.of(id)).size() > 1) {
          conflicts.add(prefix + "linked adjustment normalization must be reviewed as a family");
        }
        var linked = new HashSet<>(prior.linkedBookings(java.util.Set.of(id)));
        linked.addAll(projected.linkedBookings(java.util.Set.of(id)));
        if (linked.stream().map(yearById::get).anyMatch(closed::contains)) {
          conflicts.add(prefix + "a linked booking belongs to a closed planning year");
        }
      }
      prior
          .adjustmentAllocations()
          .forEach(
              (id, allocations) -> {
                if (!replacedRefunds.contains(id)
                    && !allocations.equals(projected.adjustmentAllocations().get(id))) {
                  conflicts.add(
                      "Individual review would invalidate a confirmed adjustment "
                          + id.statementId()
                          + ":"
                          + id.sourceOrdinal());
                }
              });
      refunds.forEach(
          refund -> {
            if (!projected.adjustmentAllocations().containsKey(refund.refund().current().id())) {
              conflicts.add(
                  refund.id() + ": individual review would invalidate the proposed split");
            }
          });
    }
    if (conflicts.isEmpty() && !dates.isEmpty()) {
      dates.sort(java.util.Comparator.naturalOrder());
      rejectUnlistedTransferChanges(portfolioId, occupied, dates, decisions, after, conflicts);
    }
    return List.copyOf(changes);
  }

  private static Map<EntryId, Kind> kinds(
      com.smartbox.investory.profile.application.AnnualBankCashFlows.Report report) {
    return report.bookings().stream()
        .collect(Collectors.toMap(row -> row.entry().id(), row -> row.kind()));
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
      } else if (refund.decision() != null && refund.decision().kind().auditedAdjustment()) {
        conflicts.add(
            prefix + "replace the audited adjustment through an individual review action");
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
        if (split.cancellationReason() != null && !booked.add(original.id())) {
          conflicts.add(prefix + "cancellation original already appears as a changed leg");
        }
        if (split.cancellationReason() != null
            && !split.supersede()
            && ((original.decision() != null && original.decision().spendingRuleId() == null)
                || (original.assignment() != null && original.assignment().ruleId() == null))) {
          conflicts.add(
              prefix + "cancelling a manually reviewed purchase requires explicit supersession");
        }
        if (split.cancellationReason() != null
            && (original.decision() == null
                ? original.exclusion() == null
                : original.decision().kind() != Kind.SPENDING)) {
          conflicts.add(prefix + "cancellation requires confirmed household purchase originals");
        }
        originals.add(new BookingChange(leg.original(), original));
      }
      changes.add(
          new RefundChange(
              split.id(),
              split.evidence(),
              new BookingChange(split.refund(), refund),
              List.copyOf(originals),
              Decision.split(Kind.REFUND, allocations),
              split.cancellationReason()));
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
    changes.forEach(change -> change.projectDecisions(after));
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
    var exclusions = BankReviewEvidence.normalizationExclusionIds(portfolioId, jdbc);
    for (var change : changes) {
      var refundId = change.refund().current().id();
      var refundOnly = Set.of(refundId);
      var previousFamily = prior.linkedBookings(refundOnly);
      var nextFamily = projected.linkedBookings(refundOnly);
      var family =
          change.originals().stream()
              .map(original -> original.current().id())
              .collect(Collectors.toCollection(HashSet::new));
      family.add(refundId);
      boolean preservesExcludedFamily =
          change.cancellationReason() != null
              && exclusions.containsAll(family)
              && family.stream().allMatch(id -> prior.linkedBookings(Set.of(id)).size() == 1)
              && nextFamily.equals(family);
      if (!preservesExcludedFamily
          && (previousFamily.stream().anyMatch(exclusions::contains)
              || nextFamily.stream().anyMatch(exclusions::contains)
              || (change.cancellationReason() != null
                  && family.stream().anyMatch(exclusions::contains)))) {
        conflicts.add("A split refund would change a manually excluded normalization group");
      }
      if (!projected.adjustmentAllocations().containsKey(refundId)) {
        conflicts.add(
            change.id()
                + ": allocations must balance, match currency and respect earlier spending and remaining caps");
      } else if (change.cancellationReason() != null && !nextFamily.equals(family)) {
        conflicts.add(change.id() + ": cancellation must list exactly the whole linked family");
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
        changes.stream()
            .flatMap(
                change ->
                    java.util.stream.Stream.concat(
                        java.util.stream.Stream.of(change.refund()),
                        change.unclassifiedCancellationOriginals().stream()))
            .map(leg -> leg.booking().bookingDate())
            .sorted()
            .toList();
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
