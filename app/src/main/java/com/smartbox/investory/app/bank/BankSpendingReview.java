package com.smartbox.investory.app.bank;

import com.smartbox.investory.integrations.bank.BankStatementLedger.LedgerTransaction;
import com.smartbox.investory.integrations.bank.MBankStatementParser;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Report;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.SpendingBudget;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import com.smartbox.investory.ui.retirement.simulation.SpendingComparisonReader;
import com.smartbox.investory.ui.retirement.simulation.SpendingComparisonReader.Row;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

public final class BankSpendingReview {
  private final JdbcTemplate jdbc;

  BankSpendingReview(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  List<Category> categories(long portfolioId) {
    return jdbc.query(
        """
        SELECT id, name FROM investory.spending_category
        WHERE portfolio_id = ? ORDER BY name_key, id
        """,
        (rs, index) -> new Category(rs.getLong("id"), rs.getString("name")),
        portfolioId);
  }

  void createCategory(long portfolioId, String name) {
    String label = name.trim();
    if (label.isBlank() || label.length() > 120) {
      throw new IllegalArgumentException("Use a category name of 1 to 120 characters");
    }
    jdbc.queryForObject(
        "SELECT investory.ensure_spending_category(?, ?)", Long.class, portfolioId, label);
  }

  private void checkCategory(long portfolioId, long categoryId) {
    if (!Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM investory.spending_category WHERE portfolio_id = ? AND id = ?)",
            Boolean.class,
            portfolioId,
            categoryId))) {
      throw new IllegalArgumentException("Spending category is not available in this portfolio");
    }
  }

  Map<EntryId, Assignment> assignments(long portfolioId) {
    return jdbc.query(
        """
        SELECT statement_id, source_ordinal, category_id, treatment, rule_id
        FROM investory.bank_spending_assignment WHERE portfolio_id = ?
        """,
        rs -> {
          var result = new HashMap<EntryId, Assignment>();
          while (rs.next()) {
            result.put(
                new EntryId(rs.getLong("statement_id"), rs.getInt("source_ordinal")),
                new Assignment(
                    rs.getObject("category_id", Long.class),
                    treatment(rs.getString("treatment")),
                    rs.getObject("rule_id", Long.class)));
          }
          return result;
        },
        portfolioId);
  }

  void assign(long portfolioId, List<EntryId> entries, Long categoryId, Treatment treatment) {
    if (categoryId != null) checkCategory(portfolioId, categoryId);
    for (var entry : entries) {
      jdbc.update(
          """
          INSERT INTO investory.bank_spending_assignment
              (statement_id, source_ordinal, portfolio_id, category_id, treatment)
          VALUES (?, ?, ?, ?, ?)
          ON CONFLICT (statement_id, source_ordinal) DO UPDATE
          SET category_id = excluded.category_id, treatment = excluded.treatment, rule_id = NULL
          """,
          entry.statementId(),
          entry.sourceOrdinal(),
          portfolioId,
          categoryId,
          name(treatment));
    }
  }

  List<Rule> activeRules(long portfolioId) {
    return jdbc.query(
        """
        SELECT id, category_id, account_match, title_match, treatment, minimum_amount, currency
        FROM investory.bank_spending_rule WHERE portfolio_id = ? AND active ORDER BY id
        """,
        (rs, index) ->
            new Rule(
                rs.getLong("id"),
                rs.getLong("category_id"),
                rs.getString("account_match"),
                rs.getString("title_match"),
                treatment(rs.getString("treatment")),
                rs.getBigDecimal("minimum_amount"),
                rs.getString("currency")),
        portfolioId);
  }

  void createRule(
      long portfolioId,
      long categoryId,
      String account,
      String title,
      Treatment treatment,
      BigDecimal minimum,
      String currency) {
    var draft = draftRule(portfolioId, categoryId, account, title, treatment, minimum, currency);
    var active = activeRules(portfolioId);
    if (active.stream().anyMatch(rule -> sameRule(rule, draft))) return;
    if (hasRuleConflict(active, draft)) {
      throw new IllegalArgumentException(
          "This rule overlaps an active import rule. Disable it or narrow this rule before saving.");
    }
    insertRule(portfolioId, draft, true);
  }

  Rule draftRule(
      long portfolioId,
      long categoryId,
      String account,
      String title,
      Treatment treatment,
      BigDecimal minimum,
      String currency) {
    checkCategory(portfolioId, categoryId);
    String accountMatch =
        account == null || account.isBlank()
            ? null
            : MBankStatementParser.counterpartyAccount(account);
    String titleMatch = normalizedTitle(title);
    if (accountMatch != null
        && !accountMatch.matches("[0-9]{26}|[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}")) {
      throw new IllegalArgumentException("Use a valid counterparty account number");
    }
    if (titleMatch != null && titleMatch.length() > 500) {
      throw new IllegalArgumentException("Use up to 500 characters for a rule title");
    }
    if (accountMatch == null && titleMatch == null) {
      throw new IllegalArgumentException("Enter an account number, an exact title, or both");
    }
    if (treatment != null && (accountMatch == null || titleMatch == null)) {
      throw new IllegalArgumentException("A treatment rule requires both account and exact title");
    }
    if ((treatment == Treatment.ANNUAL_EXTRA && minimum == null)
        || (minimum != null && minimum.signum() <= 0)) {
      throw new IllegalArgumentException(
          "Enter a positive minimum amount for an annual-extra rule");
    }
    return new Rule(
        0,
        categoryId,
        accountMatch,
        titleMatch,
        treatment,
        minimum,
        minimum == null ? null : currency);
  }

  private long insertRule(long portfolioId, Rule rule, boolean active) {
    return jdbc.queryForObject(
        """
        INSERT INTO investory.bank_spending_rule
            (portfolio_id, category_id, account_match, title_match, treatment, minimum_amount, currency, active)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
        """,
        Long.class,
        portfolioId,
        rule.categoryId(),
        rule.account(),
        rule.title(),
        name(rule.treatment()),
        rule.minimum(),
        rule.currency(),
        active);
  }

  static RulePreview preview(
      long portfolioId,
      int year,
      Rule draft,
      List<LedgerTransaction> rows,
      Report report,
      Map<EntryId, Assignment> assignments,
      List<Rule> active,
      Set<String> owned) {
    var spending =
        report.bookings().stream()
            .filter(row -> row.kind() == Kind.SPENDING)
            .map(row -> row.entry().id())
            .collect(Collectors.toSet());
    var matches = new ArrayList<EntryId>();
    var totals = new TreeMap<String, BigDecimal>();
    int conflicts = 0;
    boolean futureConflict = hasRuleConflict(active, draft);
    for (var row : rows) {
      var tx = row.transaction();
      if (tx.bookingDate().getYear() != year
          || match(
                  List.of(draft),
                  Set.of(),
                  tx.counterpartyAccount(),
                  row.title(),
                  tx.amount(),
                  tx.currency())
              == null) continue;
      var id = new EntryId(row.statementId(), row.sourceOrdinal());
      boolean activeMatch =
          active.stream()
              .filter(rule -> !sameRule(rule, draft))
              .anyMatch(
                  rule ->
                      match(
                              List.of(rule),
                              owned,
                              tx.counterpartyAccount(),
                              row.title(),
                              tx.amount(),
                              tx.currency())
                          != null);
      if (!spending.contains(id)
          || assignments.containsKey(id)
          || activeMatch
          || (tx.counterpartyAccount() != null && owned.contains(tx.counterpartyAccount()))) {
        conflicts++;
        continue;
      }
      matches.add(id);
      totals.merge(tx.currency(), tx.amount().negate(), BigDecimal::add);
    }
    matches.sort(
        java.util.Comparator.comparingLong(EntryId::statementId)
            .thenComparingInt(EntryId::sourceOrdinal));
    String snapshot =
        portfolioId
            + "|"
            + year
            + "|"
            + draft
            + "|"
            + matches
            + "|"
            + totals
            + "|"
            + conflicts
            + "|"
            + futureConflict;
    // This is a stale-preview check, not an authorization token.
    String revision = previewRevision(snapshot);
    return new RulePreview(
        draft,
        List.copyOf(matches),
        java.util.Collections.unmodifiableMap(totals),
        conflicts,
        futureConflict,
        revision);
  }

  private static String previewRevision(String snapshot) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(snapshot.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  void applyPreview(long portfolioId, RulePreview preview, boolean remember) {
    if (preview.matches().isEmpty()) return;
    Rule draft = preview.rule();
    var active = activeRules(portfolioId);
    var identical = active.stream().filter(rule -> sameRule(rule, draft)).findFirst();
    if (remember && preview.futureConflict()) {
      throw new IllegalArgumentException(
          "Conflicting import rules must be resolved before remembering this rule");
    }
    long ruleId = identical.map(Rule::id).orElseGet(() -> insertRule(portfolioId, draft, remember));
    jdbc.batchUpdate(
        """
        INSERT INTO investory.bank_spending_assignment
            (statement_id, source_ordinal, portfolio_id, category_id, treatment, rule_id)
        VALUES (?, ?, ?, ?, ?, ?)
        """,
        preview.matches(),
        500,
        (ps, entry) -> {
          ps.setLong(1, entry.statementId());
          ps.setInt(2, entry.sourceOrdinal());
          ps.setLong(3, portfolioId);
          ps.setLong(4, draft.categoryId());
          ps.setString(5, draft.treatment().name());
          ps.setLong(6, ruleId);
        });
  }

  private static boolean sameRule(Rule left, Rule right) {
    return left.categoryId() == right.categoryId()
        && Objects.equals(left.account(), right.account())
        && Objects.equals(left.title(), right.title())
        && left.treatment() == right.treatment()
        && Objects.equals(left.currency(), right.currency())
        && (left.minimum() == null
            ? right.minimum() == null
            : right.minimum() != null && left.minimum().compareTo(right.minimum()) == 0);
  }

  private static boolean hasRuleConflict(List<Rule> active, Rule draft) {
    return active.stream()
        .anyMatch(
            rule ->
                !sameRule(rule, draft)
                    && (rule.account() == null
                        || draft.account() == null
                        || rule.account().equals(draft.account()))
                    && (rule.title() == null
                        || draft.title() == null
                        || rule.title().equals(draft.title()))
                    && (rule.currency() == null
                        || draft.currency() == null
                        || rule.currency().equals(draft.currency())));
  }

  boolean disableRule(long portfolioId, long ruleId) {
    return jdbc.update(
            "UPDATE investory.bank_spending_rule SET active = false WHERE id = ? AND portfolio_id = ?",
            ruleId,
            portfolioId)
        != 0;
  }

  void applyRules(long portfolioId, long statementId, Set<String> ownedAccounts) {
    var rules = activeRules(portfolioId);
    if (rules.isEmpty()) return;
    var bookings =
        jdbc.query(
            """
        SELECT t.source_ordinal, t.counterparty_account, t.title, t.signed_amount, a.currency
        FROM investory.bank_ledger_transaction t
        JOIN investory.bank_ledger_statement s ON s.id = t.statement_id
        JOIN investory.bank_ledger_account a ON a.id = s.account_id
        WHERE a.profile_id = ? AND t.statement_id = ? AND t.signed_amount < 0
        AND NOT EXISTS (
            SELECT 1 FROM investory.bank_review_decision d
            WHERE d.statement_id = t.statement_id AND d.source_ordinal = t.source_ordinal)
        """,
            (rs, index) ->
                new Candidate(
                    rs.getInt("source_ordinal"),
                    match(
                        rules,
                        ownedAccounts,
                        rs.getString("counterparty_account"),
                        rs.getString("title"),
                        rs.getBigDecimal("signed_amount"),
                        rs.getString("currency"))),
            portfolioId,
            statementId);
    var matches = bookings.stream().filter(booking -> booking.rule() != null).toList();
    if (matches.isEmpty()) return;
    jdbc.batchUpdate(
        """
        INSERT INTO investory.bank_spending_assignment
            (statement_id, source_ordinal, portfolio_id, category_id, treatment, rule_id)
        VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (statement_id, source_ordinal) DO NOTHING
        """,
        matches,
        500,
        (ps, booking) -> {
          ps.setLong(1, statementId);
          ps.setInt(2, booking.ordinal());
          ps.setLong(3, portfolioId);
          ps.setLong(4, booking.rule().categoryId());
          ps.setString(5, name(booking.rule().treatment()));
          ps.setLong(6, booking.rule().id());
        });
  }

  static Rule match(
      List<Rule> rules,
      Set<String> ownedAccounts,
      String account,
      String title,
      BigDecimal signedAmount,
      String currency) {
    if (signedAmount.signum() >= 0 || (account != null && ownedAccounts.contains(account))) {
      return null;
    }
    String normalized = normalizedTitle(title);
    Rule result = null;
    for (var rule : rules) {
      if (rule.account() != null && !rule.account().equals(account)
          || rule.title() != null && !rule.title().equals(normalized)
          || rule.minimum() != null
              && (!rule.currency().equals(currency)
                  || signedAmount.negate().compareTo(rule.minimum()) < 0)) {
        continue;
      }
      if (result != null) return null;
      result = rule;
    }
    return result;
  }

  private static String normalizedTitle(String title) {
    if (title == null) return null;
    String normalized =
        Normalizer.normalize(title, Normalizer.Form.NFC)
            .replaceAll("(?U)\\s+", " ")
            .strip()
            .toLowerCase(Locale.ROOT);
    return normalized.isEmpty() ? null : normalized;
  }

  static SpendingComparisonReader.Comparison monitor(
      SpendingBudget budget,
      Report report,
      Map<EntryId, Assignment> assignments,
      Map<Long, String> categoryNames,
      LocalDate from,
      LocalDate through,
      int plannedMonths,
      boolean includeAnnualExtras,
      boolean covered,
      Function<Entry, BigDecimal> convert) {
    var months = BigDecimal.valueOf(plannedMonths);
    var groups = new LinkedHashMap<Long, Bucket>();
    for (var group : budget.groups()) {
      var existing = groups.get(group.categoryId());
      if (existing == null) {
        groups.put(
            group.categoryId(),
            new Bucket(
                group.categoryId(),
                group.name(),
                "RECURRING",
                group.monthlyAmount().multiply(months)));
      } else {
        existing.label += " / " + group.name();
        existing.planned = existing.planned.add(group.monthlyAmount().multiply(months));
      }
    }
    var other =
        new Bucket(
            null, "Other planned monthly costs", null, budget.otherMonthlyCosts().multiply(months));
    var extras =
        new Bucket(
            null,
            "Annual extras",
            "ANNUAL_EXTRA",
            includeAnnualExtras ? budget.annualExtras() : null);
    var unassigned = new Bucket(null, "Unassigned bank spending", "UNASSIGNED", null);
    var outside = new Bucket(null, "Outside household budget", "OUTSIDE_BUDGET", null);
    var all = new Bucket(null, "Total", "ALL_SPENDING", null);
    var comparable = new Bucket(null, "", null, null);
    var unresolved = new Bucket(null, "", null, null);
    BigDecimal gross = BigDecimal.ZERO;
    boolean grossAvailable = true;
    int missing = 0;
    int unresolvedCount = 0;
    int estimateCount = 0;
    boolean observed = covered;
    for (var booking : report.bookings()) {
      var entry = booking.entry();
      if (entry.bookingDate().isBefore(from) || entry.bookingDate().isAfter(through)) continue;
      observed = true;
      if (booking.kind() == Kind.REVIEW) {
        unresolvedCount++;
        if (entry.amount().signum() < 0) {
          try {
            unresolved.actual = unresolved.actual.subtract(convert.apply(entry));
          } catch (CurrencyConversionUnavailableException e) {
            unresolved.actualMissing = true;
            missing++;
          }
        }
        continue;
      }
      boolean estimated = booking.kind() == Kind.ESTIMATED_ALLOCATION;
      boolean purchase = booking.kind() == Kind.SPENDING;
      var amounts = report.spendingAmounts(booking);
      if (amounts.isEmpty()) continue;
      if (estimated) estimateCount++;
      all.bookings++;
      Map<EntryId, BigDecimal> converted;
      try {
        converted = BankReviewEvidence.convertPortions(entry, amounts, convert);
      } catch (CurrencyConversionUnavailableException e) {
        converted = null;
        missing++;
        if (purchase) grossAvailable = false;
      }
      for (var allocation : amounts.entrySet()) {
        var assignment = assignments.get(allocation.getKey());
        Bucket bucket;
        if (assignment == null || !assignment.complete()) {
          bucket = unassigned;
        } else if (assignment.treatment() == Treatment.OUTSIDE_BUDGET) {
          bucket = outside;
        } else if (assignment.treatment() == Treatment.ANNUAL_EXTRA) {
          bucket = extras;
        } else {
          var id = assignment.categoryId();
          bucket =
              groups.computeIfAbsent(
                  id,
                  key ->
                      new Bucket(
                          key,
                          categoryNames.getOrDefault(key, "Unbudgeted category"),
                          "RECURRING",
                          null));
        }
        boolean isComparable = bucket != outside && (includeAnnualExtras || bucket != extras);
        bucket.bookings++;
        if (converted != null) {
          var amount = converted.get(allocation.getKey()).negate();
          bucket.add(amount, estimated);
          all.add(amount, estimated);
          if (isComparable) comparable.add(amount, estimated);
          if (purchase) gross = gross.add(amount);
        } else {
          bucket.missing(estimated);
          all.missing(estimated);
          if (isComparable) comparable.missing(estimated);
        }
      }
    }
    var rows = new ArrayList<>(groups.values());
    rows.add(other);
    rows.add(extras);
    if (outside.bookings > 0) rows.add(outside);
    rows.add(unassigned);
    all.planned =
        rows.stream()
            .map(bucket -> bucket.planned)
            .filter(Objects::nonNull)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    boolean hasObservations = observed;
    return new SpendingComparisonReader.Comparison(
        budget.planName(),
        rows.stream().map(bucket -> bucket.row(hasObservations, bucket)).toList(),
        all.row(observed, comparable),
        observed && grossAvailable ? gross : null,
        missing,
        unassigned.bookings,
        unassigned.amount(observed, false),
        unresolvedCount,
        unresolved.amount(observed, false),
        estimateCount,
        0,
        null,
        null,
        0,
        0,
        observed);
  }

  private static final class Bucket {
    private final Long categoryId;
    private final String drillDownBucket;
    private String label;
    private BigDecimal planned;
    private BigDecimal actual = BigDecimal.ZERO;
    private BigDecimal estimated = BigDecimal.ZERO;
    private boolean actualMissing;
    private boolean estimatedMissing;
    private int bookings;

    Bucket(Long categoryId, String label, String drillDownBucket, BigDecimal planned) {
      this.categoryId = categoryId;
      this.label = label;
      this.drillDownBucket = drillDownBucket;
      this.planned = planned;
    }

    void add(BigDecimal amount, boolean estimate) {
      if (estimate) estimated = estimated.add(amount);
      else actual = actual.add(amount);
    }

    void missing(boolean estimate) {
      if (estimate) estimatedMissing = true;
      else actualMissing = true;
    }

    BigDecimal amount(boolean observed, boolean estimate) {
      if (!observed || (estimate ? estimatedMissing : actualMissing)) return null;
      return estimate ? estimated : actual;
    }

    Row row(boolean observed, Bucket comparable) {
      var booked = comparable.amount(observed, false);
      var variance = planned == null || booked == null ? null : booked.subtract(planned);
      var utilization =
          variance == null || planned.signum() <= 0
              ? null
              : booked.movePointRight(2).divide(planned, 1, RoundingMode.HALF_UP);
      if (drillDownBucket == null) {
        return new Row(categoryId, label, planned, null, null, null, null, 0, null);
      }
      return new Row(
          categoryId,
          label,
          planned,
          amount(observed, false),
          amount(observed, true),
          variance,
          utilization,
          bookings,
          drillDownBucket);
    }
  }

  private static Treatment treatment(String value) {
    return value == null ? null : Treatment.valueOf(value);
  }

  private static String name(Treatment treatment) {
    return treatment == null ? null : treatment.name();
  }

  public enum Treatment {
    RECURRING("Recurring"),
    ANNUAL_EXTRA("Annual extra"),
    OUTSIDE_BUDGET("Outside household budget");

    private final String label;

    Treatment(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }
  }

  public record Category(long id, String name) {}

  public record Assignment(Long categoryId, Treatment treatment, Long ruleId) {
    boolean complete() {
      return treatment != null && (categoryId != null || treatment == Treatment.OUTSIDE_BUDGET);
    }
  }

  public record Rule(
      long id,
      long categoryId,
      String account,
      String title,
      Treatment treatment,
      BigDecimal minimum,
      String currency) {}

  public record RulePreview(
      Rule rule,
      List<EntryId> matches,
      Map<String, BigDecimal> totals,
      int conflicts,
      boolean futureConflict,
      String revision) {}

  private record Candidate(int ordinal, Rule rule) {}
}
