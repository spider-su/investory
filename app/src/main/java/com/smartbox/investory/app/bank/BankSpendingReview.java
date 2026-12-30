package com.smartbox.investory.app.bank;

import com.smartbox.investory.integrations.bank.BankStatementLedger.LedgerTransaction;
import com.smartbox.investory.integrations.bank.MBankStatementParser;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.ClassifiedBooking;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.FundingPurpose;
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
import java.util.Comparator;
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
        SELECT *
        FROM investory.bank_spending_rule WHERE portfolio_id = ? AND active ORDER BY id
        """,
        (rs, index) ->
            new Rule(
                rs.getLong("id"),
                rs.getObject("category_id", Long.class),
                rs.getString("account_match"),
                rs.getString("title_match"),
                treatment(rs.getString("treatment")),
                rs.getBigDecimal("minimum_amount"),
                rs.getString("currency"),
                new Conditions(
                    Direction.valueOf(rs.getString("direction")),
                    rs.getObject("source_account_id", Long.class),
                    rs.getString("counterparty_match"),
                    MatchMode.valueOf(rs.getString("counterparty_mode")),
                    MatchMode.valueOf(rs.getString("title_mode")),
                    rs.getBoolean("normalized_merchant"),
                    rs.getString("operation_match"),
                    MatchMode.valueOf(rs.getString("operation_mode")),
                    canonicalAmount(rs.getBigDecimal("maximum_amount")),
                    rs.getBoolean("minimum_exclusive"),
                    rs.getString("registered_purpose")),
                enumValue(rs.getString("economic_kind"), Kind.class),
                rs.getObject("rental_asset_id", Long.class),
                enumValue(rs.getString("funding_purpose"), FundingPurpose.class)),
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
    createRule(
        portfolioId,
        new RuleForm(
            categoryId,
            account,
            title,
            treatment,
            minimum,
            minimum == null ? null : currency,
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null));
  }

  void createRule(long portfolioId, RuleForm form) {
    var draft = draftRule(portfolioId, form);
    var active = activeRules(portfolioId);
    if (active.stream().anyMatch(rule -> sameRule(rule, draft))) return;
    insertRule(portfolioId, draft, true);
  }

  Rule draftRule(long portfolioId, RuleForm form) {
    if (form.categoryId() != null) checkCategory(portfolioId, form.categoryId());
    if (form.sourceAccountId() != null
        && !Boolean.TRUE.equals(
            jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM investory.bank_ledger_account WHERE profile_id = ? AND id = ?)",
                Boolean.class,
                portfolioId,
                form.sourceAccountId()))) {
      throw new IllegalArgumentException("Bank account is not available in this portfolio");
    }
    if (form.ruleRentalAssetId() != null
        && !BankReviewEvidence.rentalAvailable(jdbc, portfolioId, form.ruleRentalAssetId())) {
      throw new IllegalArgumentException("Rental holding is not available in this portfolio");
    }
    var accountMatch = normalizedAccount(form.account());
    boolean merchantMode = Boolean.TRUE.equals(form.merchant());
    var titleMatch = merchantMode ? merchant(form.title()) : matchingTitle(form.title());
    var counterpartyMatch = normalizedTitle(form.counterpartyName());
    var operationMatch = normalizedTitle(form.operation());
    var registeredPurpose =
        form.registeredPurpose() == null ? null : form.registeredPurpose().strip();
    if (registeredPurpose != null && registeredPurpose.isBlank()) registeredPurpose = null;
    var currency = normalizedTitle(form.currency());
    if (currency != null) {
      currency = currency.toUpperCase(Locale.ROOT);
      if (!Boolean.TRUE.equals(
          jdbc.queryForObject(
              "SELECT EXISTS (SELECT 1 FROM investory.currencies WHERE id = ?)",
              Boolean.class,
              currency))) {
        throw new IllegalArgumentException("Choose a supported booking currency");
      }
    }
    if (accountMatch != null
        && !accountMatch.matches("[0-9]{26}|[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}")) {
      throw new IllegalArgumentException("Use a valid counterparty account number");
    }
    if (java.util.stream.Stream.of(titleMatch, counterpartyMatch, operationMatch, registeredPurpose)
        .anyMatch(value -> value != null && value.length() > 500)) {
      throw new IllegalArgumentException("Use up to 500 characters per rule text field");
    }
    if (form.categoryId() == null
        && form.treatment() == null
        && form.economicKind() == null
        && form.ruleRentalAssetId() == null
        && form.ruleFundingPurpose() == null) {
      throw new IllegalArgumentException("Choose at least one rule output");
    }
    if (form.economicKind() != null && !RULE_KINDS.contains(form.economicKind())) {
      throw new IllegalArgumentException("This classification requires individual review");
    }
    var minimum = canonicalAmount(form.minimum());
    var maximum = canonicalAmount(form.maximum());
    boolean minimumExclusive = Boolean.TRUE.equals(form.minimumExclusive());
    int requiredOrder = minimumExclusive ? -1 : 0;
    if ((minimum != null && minimum.signum() <= 0)
        || (maximum != null && maximum.signum() <= 0)
        || (minimumExclusive && minimum == null)
        || (minimum != null && maximum != null && minimum.compareTo(maximum) > requiredOrder)
        || ((minimum != null || maximum != null) && currency == null)) {
      throw new IllegalArgumentException(
          "Use positive ordered amount bounds and select the booking currency");
    }
    var rule =
        new Rule(
            0,
            form.categoryId(),
            accountMatch,
            titleMatch,
            form.treatment(),
            minimum,
            currency,
            new Conditions(
                coalesce(form.direction(), Direction.OUTGOING),
                form.sourceAccountId(),
                counterpartyMatch,
                coalesce(form.counterpartyMode(), MatchMode.EXACT),
                coalesce(form.titleMode(), MatchMode.EXACT),
                merchantMode,
                operationMatch,
                coalesce(form.operationMode(), MatchMode.EXACT),
                maximum,
                minimumExclusive,
                registeredPurpose),
            form.economicKind(),
            form.ruleRentalAssetId(),
            form.ruleFundingPurpose());
    if (registeredPurpose != null && !rule.hasRegisteredPurposeEvidence()) {
      throw new IllegalArgumentException(
          "A registered purpose requires an account and an exact title or operation");
    }
    if (!rule.scoped()) {
      throw new IllegalArgumentException(
          "Use a counterparty account with an exact title or operation, a statement account with an exact operation, or exact counterparty name with title and exact operation");
    }
    return rule;
  }

  private static BigDecimal canonicalAmount(BigDecimal amount) {
    return amount == null ? null : amount.stripTrailingZeros();
  }

  private long insertRule(long portfolioId, Rule rule, boolean active) {
    var c = rule.conditions();
    return jdbc.queryForObject(
        """
        INSERT INTO investory.bank_spending_rule
            (portfolio_id, category_id, account_match, title_match, treatment, minimum_amount, currency, active,
             direction, source_account_id, counterparty_match, counterparty_mode, title_mode, normalized_merchant,
             operation_match, operation_mode, maximum_amount, economic_kind, rental_asset_id, funding_purpose,
             minimum_exclusive, registered_purpose)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
        """,
        Long.class,
        portfolioId,
        rule.categoryId(),
        rule.account(),
        rule.title(),
        name(rule.treatment()),
        rule.minimum(),
        rule.currency(),
        active,
        c.direction().name(),
        c.sourceAccountId(),
        c.counterparty(),
        c.counterpartyMode().name(),
        c.titleMode().name(),
        c.merchant(),
        c.operation(),
        c.operationMode().name(),
        c.maximum(),
        name(rule.kind()),
        rule.rentalAssetId(),
        name(rule.fundingPurpose()),
        c.minimumExclusive(),
        c.registeredPurpose());
  }

  static RulePreview preview(
      long portfolioId,
      int year,
      Rule draft,
      List<LedgerTransaction> rows,
      Report report,
      Map<EntryId, Decision> decisions,
      Map<EntryId, Assignment> assignments,
      List<Rule> active,
      Set<String> owned,
      Set<EntryId> excluded) {
    var kinds = bookingKinds(report);
    var protectedIds = protectedIds(decisions, excluded);
    var matches = new ArrayList<EntryId>();
    var details = new ArrayList<PreviewRow>();
    var totals = new TreeMap<String, BigDecimal>();
    int conflicts = 0;
    var candidates =
        new ArrayList<>(active.stream().filter(rule -> !sameRule(rule, draft)).toList());
    candidates.add(draft);
    for (var row : rows) {
      var tx = row.transaction();
      var facts = RuleFacts.from(row);
      if (tx.bookingDate().getYear() != year || !matches(draft, facts)) continue;
      var id = new EntryId(row.statementId(), row.sourceOrdinal());
      var currentKind = kinds.getOrDefault(id, Kind.REVIEW);
      var currentDecision = decisions.get(id);
      var currentAssignment = assignments.get(id);
      var resolution = resolve(candidates, facts);
      var effect =
          eligible(
              draft,
              facts,
              currentKind,
              currentDecision,
              currentAssignment,
              protectedIds.contains(id) || owned(facts, owned),
              true);
      String status;
      if (!effect) {
        status = "Protected decision, relationship, or incompatible output";
      } else if (!resolution.conflicts().isEmpty()) {
        status =
            "Conflicting rules " + resolution.conflicts().stream().filter(n -> n != 0).toList();
      } else if (!resolution.ruleIds().contains(0L)) {
        status = "More specific active rule " + resolution.ruleIds();
      } else if (resolution.ruleIds().size() > 1
          && !eligible(
              resolution.winner(),
              facts,
              currentKind,
              currentDecision,
              currentAssignment,
              protectedIds.contains(id) || owned(facts, owned),
              true)) {
        status = "Combined rule outputs cannot apply to this booking";
      } else {
        status = "Eligible";
        matches.add(id);
        totals.merge(tx.currency(), tx.amount().abs(), BigDecimal::add);
      }
      if (!"Eligible".equals(status)) {
        conflicts++;
      }
      details.add(
          new PreviewRow(
              id.statementId() + ":" + id.sourceOrdinal(),
              tx.bookingDate(),
              row.title(),
              tx.amount(),
              tx.currency(),
              currentKind,
              currentDecision,
              currentAssignment,
              status));
    }
    String revision =
        previewRevision(portfolioId + "|" + year + "|" + draft + "|" + details + "|" + active);
    return new RulePreview(
        draft,
        List.copyOf(matches),
        java.util.Collections.unmodifiableMap(totals),
        conflicts,
        List.copyOf(details),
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

  void applyPreview(long portfolioId, RulePreview preview, boolean remember, String actor) {
    if (preview.matches().isEmpty()) return;
    Rule draft = preview.rule();
    var active = activeRules(portfolioId);
    var identical = active.stream().filter(rule -> sameRule(rule, draft)).findFirst();
    long ruleId = identical.map(Rule::id).orElseGet(() -> insertRule(portfolioId, draft, remember));
    for (var id : preview.matches()) {
      apply(portfolioId, id, draft, ruleId);
      audit(
          portfolioId,
          id,
          List.of(ruleId),
          "APPLIED",
          actor,
          preview.revision(),
          draft.explanation());
    }
  }

  private static boolean sameRule(Rule left, Rule right) {
    return Objects.equals(left.categoryId(), right.categoryId())
        && Objects.equals(left.account(), right.account())
        && Objects.equals(left.title(), right.title())
        && left.treatment() == right.treatment()
        && Objects.equals(left.currency(), right.currency())
        && Objects.equals(canonicalAmount(left.minimum()), canonicalAmount(right.minimum()))
        && left.conditions().equals(right.conditions())
        && left.kind() == right.kind()
        && Objects.equals(left.rentalAssetId(), right.rentalAssetId())
        && left.fundingPurpose() == right.fundingPurpose();
  }

  boolean disableRule(long portfolioId, long ruleId) {
    return jdbc.update(
            "UPDATE investory.bank_spending_rule SET active = false WHERE id = ? AND portfolio_id = ?",
            ruleId,
            portfolioId)
        != 0;
  }

  static List<ActiveRuleGroup> reviewActive(
      long portfolioId,
      List<LedgerTransaction> rows,
      Report report,
      Map<EntryId, Decision> decisions,
      Map<EntryId, Assignment> assignments,
      List<Rule> active,
      Set<String> ownedAccounts,
      Set<EntryId> excluded,
      String scope) {
    if (active.isEmpty()) return List.of();
    var kinds = bookingKinds(report);
    var protectedIds = protectedIds(decisions, excluded);
    var groups = new LinkedHashMap<ActiveRuleKey, List<ActiveRuleRow>>();
    for (var row : rows) {
      var id = new EntryId(row.statementId(), row.sourceOrdinal());
      var current = kinds.get(id);
      if (current == null) continue;
      var facts = RuleFacts.from(row);
      var resolution = resolve(active, facts);
      if (resolution.ruleIds().isEmpty()) continue;
      var proposed = resolution.winner();
      var decision = decisions.get(id);
      var assignment = assignments.get(id);
      boolean protectedBooking =
          decision != null
              || assignment != null
              || protectedIds.contains(id)
              || owned(facts, ownedAccounts)
              || (current != Kind.REVIEW && current != Kind.SPENDING);
      String status;
      if (protectedBooking) {
        status = "Protected owner decision or relationship";
      } else if (proposed == null) {
        status = "Conflicting rules " + resolution.ruleIds();
      } else if (!eligible(proposed, facts, current, null, null, false, true)) {
        status = "Rule output is incompatible with this booking";
      } else {
        status = "Ready";
      }
      var key =
          new ActiveRuleKey(
              facts.accountId(),
              facts.currency(),
              merchant(facts.title()),
              facts.counterparty(),
              facts.account(),
              resolution.ruleIds(),
              proposed);
      groups
          .computeIfAbsent(key, unused -> new ArrayList<>())
          .add(
              new ActiveRuleRow(
                  id,
                  row.transaction().bookingDate(),
                  row.title(),
                  facts.amount(),
                  current,
                  decision,
                  assignment,
                  status));
    }
    return groups.entrySet().stream()
        .filter(
            entry ->
                entry.getValue().stream()
                    .anyMatch(
                        row -> !row.status().equals("Protected owner decision or relationship")))
        .map(
            entry -> {
              var key = entry.getKey();
              var groupRows = List.copyOf(entry.getValue());
              var eligible =
                  groupRows.stream().filter(row -> row.status().equals("Ready")).toList();
              var evidence =
                  active.stream()
                      .filter(rule -> key.ruleIds().contains(rule.id()))
                      .map(Rule::explanation)
                      .distinct()
                      .toList();
              return new ActiveRuleGroup(
                  previewRevision(
                      scope.length()
                          + ":"
                          + scope
                          + "|"
                          + portfolioId
                          + "|"
                          + key
                          + "|"
                          + groupRows),
                  key.accountId(),
                  key.currency(),
                  key.merchant(),
                  key.counterparty(),
                  evidence,
                  key.ruleIds(),
                  key.winner(),
                  groupRows,
                  eligible.stream().map(ActiveRuleRow::id).toList(),
                  eligible.stream()
                      .map(ActiveRuleRow::amount)
                      .map(BigDecimal::abs)
                      .reduce(BigDecimal.ZERO, BigDecimal::add),
                  eligible.stream()
                      .map(ActiveRuleRow::amount)
                      .reduce(BigDecimal.ZERO, BigDecimal::add));
            })
        .toList();
  }

  void applyActiveReview(long portfolioId, ActiveRuleGroup group, String actor) {
    for (var id : group.eligible()) {
      apply(portfolioId, id, group.proposed(), group.proposed().id());
      audit(
          portfolioId,
          id,
          group.ruleIds(),
          "APPLIED",
          actor,
          group.revision(),
          String.join("; ", group.evidence()));
    }
  }

  int applyRules(
      long portfolioId,
      long statementId,
      List<LedgerTransaction> rows,
      Map<EntryId, Kind> kinds,
      Map<EntryId, Decision> decisions,
      Set<String> ownedAccounts,
      Set<EntryId> excluded,
      String actor) {
    var rules = activeRules(portfolioId);
    if (rules.isEmpty()) return 0;
    var assignments = assignments(portfolioId);
    var protectedIds = protectedIds(decisions, excluded);
    int conflicts = 0;
    for (var row : rows) {
      if (row.statementId() != statementId) continue;
      var id = new EntryId(statementId, row.sourceOrdinal());
      var facts = RuleFacts.from(row);
      var current = kinds.getOrDefault(id, Kind.REVIEW);
      if (protectedIds.contains(id)
          || owned(facts, ownedAccounts)
          || decisions.containsKey(id)
          || assignments.containsKey(id)
          || current != Kind.REVIEW) {
        continue;
      }
      var resolution = resolve(rules, facts);
      if (resolution.ruleIds().isEmpty()) continue;
      var proposed = resolution.winner();
      if (proposed == null || !eligible(proposed, facts, current, null, null, false, false)) {
        audit(portfolioId, id, resolution.ruleIds(), "CONFLICT", actor, null, null);
        conflicts++;
      } else {
        apply(portfolioId, id, proposed, proposed.id());
        audit(
            portfolioId,
            id,
            resolution.ruleIds(),
            "APPLIED",
            actor,
            null,
            rules.stream()
                .filter(rule -> resolution.ruleIds().contains(rule.id()))
                .map(Rule::explanation)
                .distinct()
                .collect(Collectors.joining("; ")));
      }
    }
    return conflicts;
  }

  static Map<EntryId, Kind> bookingKinds(Report report) {
    return report.bookings().stream()
        .collect(Collectors.toMap(row -> row.entry().id(), row -> row.kind()));
  }

  static boolean needsBudgetAssignment(
      Report report, ClassifiedBooking booking, Map<EntryId, Assignment> assignments) {
    return report.spendingAmounts(booking).keySet().stream()
        .anyMatch(id -> missingAssignment(assignments.get(id)));
  }

  private static boolean missingAssignment(Assignment assignment) {
    return assignment == null || !assignment.complete();
  }

  static RuleForm suggestRule(List<LedgerTransaction> rows) {
    if (rows.isEmpty()) throw new IllegalArgumentException("Select at least one booking");
    var facts = rows.stream().map(RuleFacts::from).toList();
    var party = common(facts, row -> normalizedTitle(row.counterparty()));
    var account = common(facts, row -> normalizedAccount(row.account()));
    if (account != null && !account.matches("[0-9]{26}|[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}")) {
      account = null;
    }
    var title = common(facts, row -> matchingTitle(row.title()));
    boolean useMerchant = title == null;
    if (useMerchant) title = common(facts, row -> merchant(row.title()));
    var operation = common(facts, row -> normalizedTitle(row.operation()));
    if (party == null && account == null && title == null && operation == null) {
      throw new IllegalArgumentException(
          "The selected bookings have no common counterparty, title or operation");
    }
    var direction =
        common(facts, row -> row.amount().signum() < 0 ? Direction.OUTGOING : Direction.INCOMING);
    return new RuleForm(
        null,
        account,
        title,
        null,
        null,
        common(facts, RuleFacts::currency),
        coalesce(direction, Direction.EITHER),
        common(facts, RuleFacts::accountId),
        party,
        MatchMode.EXACT,
        MatchMode.EXACT,
        useMerchant && title != null,
        operation,
        MatchMode.EXACT,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  static RuleForm exactGroupRule(
      List<LedgerTransaction> rows,
      Long categoryId,
      Treatment treatment,
      BigDecimal minimum,
      Set<String> ownedAccounts) {
    var shared = suggestRule(rows);
    if (shared.sourceAccountId() == null
        || shared.currency() == null
        || shared.direction() != Direction.OUTGOING
        || shared.title() == null
        || Boolean.TRUE.equals(shared.merchant())
        || shared.operation() == null
        || (shared.account() == null && shared.counterpartyName() == null)
        || rows.stream().map(RuleFacts::from).anyMatch(facts -> owned(facts, ownedAccounts))) {
      throw new IllegalArgumentException(
          "Remember only a group with the same source account, currency, exact merchant evidence, title and operation.");
    }
    return new RuleForm(
        categoryId,
        shared.account(),
        shared.title(),
        treatment,
        minimum,
        shared.currency(),
        Direction.OUTGOING,
        shared.sourceAccountId(),
        shared.counterpartyName(),
        MatchMode.EXACT,
        MatchMode.EXACT,
        false,
        shared.operation(),
        MatchMode.EXACT,
        null,
        Kind.SPENDING,
        null,
        null,
        null,
        null);
  }

  private static <T> T common(List<RuleFacts> facts, Function<RuleFacts, T> field) {
    var first = field.apply(facts.getFirst());
    return first != null && facts.stream().allMatch(row -> first.equals(field.apply(row)))
        ? first
        : null;
  }

  private static Set<EntryId> protectedIds(
      Map<EntryId, Decision> decisions, Set<EntryId> excluded) {
    var result = new java.util.HashSet<>(excluded);
    decisions.values().forEach(decision -> decision.originals().forEach(result::add));
    return result;
  }

  private static boolean owned(RuleFacts facts, Set<String> owned) {
    var account = normalizedAccount(facts.account());
    return account != null && owned.contains(account);
  }

  private static boolean eligible(
      Rule rule,
      RuleFacts facts,
      Kind current,
      Decision decision,
      Assignment assignment,
      boolean protectedBooking,
      boolean historical) {
    if (protectedBooking
        || assignment != null
        || (current != Kind.REVIEW && current != Kind.SPENDING)) {
      return false;
    }
    boolean changesDecision =
        rule.kind() != null || rule.rentalAssetId() != null || rule.fundingPurpose() != null;
    boolean linksSpending = rule.categoryId() != null || rule.treatment() != null;
    if (changesDecision && decision != null) return false;
    var proposed = coalesce(rule.kind(), current);
    if (proposed.rental() != (rule.rentalAssetId() != null)
        || (proposed == Kind.BUSINESS_FUNDING) != (rule.fundingPurpose() != null)) return false;
    if (linksSpending
        && (facts.amount().signum() >= 0
            || (proposed != Kind.SPENDING && (historical || proposed != Kind.REVIEW))))
      return false;
    return switch (proposed) {
      case SPENDING, CASH_WITHDRAWAL, RENTAL_COST -> facts.amount().signum() < 0;
      case INCOME, RENTAL_RECEIPT, BUSINESS_FUNDING -> facts.amount().signum() > 0;
      default -> true;
    };
  }

  private void apply(long portfolioId, EntryId id, Rule rule, long ruleId) {
    if (rule.kind() != null) {
      jdbc.update(
          """
          INSERT INTO investory.bank_review_decision
              (statement_id, source_ordinal, kind, rental_asset_id, funding_purpose, spending_rule_id)
          VALUES (?, ?, ?, ?, ?, ?)
          """,
          id.statementId(),
          id.sourceOrdinal(),
          rule.kind().name(),
          rule.rentalAssetId(),
          name(rule.fundingPurpose()),
          ruleId);
    }
    if (rule.categoryId() != null || rule.treatment() != null) {
      jdbc.update(
          """
          INSERT INTO investory.bank_spending_assignment
              (statement_id, source_ordinal, portfolio_id, category_id, treatment, rule_id)
          VALUES (?, ?, ?, ?, ?, ?)
          """,
          id.statementId(),
          id.sourceOrdinal(),
          portfolioId,
          rule.categoryId(),
          name(rule.treatment()),
          ruleId);
    }
  }

  private void audit(
      long portfolioId,
      EntryId id,
      List<Long> rules,
      String outcome,
      String actor,
      String revision,
      String explanation) {
    jdbc.update(
        """
        INSERT INTO investory.bank_spending_rule_application
            (portfolio_id, statement_id, source_ordinal, rule_ids, outcome, actor, revision, explanation)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """,
        portfolioId,
        id.statementId(),
        id.sourceOrdinal(),
        rules.toString(),
        outcome,
        actor,
        revision,
        explanation);
  }

  Map<String, String> importRuleConflicts(long portfolioId, int year) {
    return jdbc.query(
        """
        SELECT DISTINCT ON (e.statement_id, e.source_ordinal) e.statement_id, e.source_ordinal, e.rule_ids
        FROM investory.bank_spending_rule_application e
        JOIN investory.bank_ledger_transaction t USING (statement_id, source_ordinal)
        WHERE e.portfolio_id = ? AND t.booking_date BETWEEN ? AND ? AND e.outcome = 'CONFLICT'
        AND NOT EXISTS (
            SELECT 1 FROM investory.bank_spending_rule_application a
            WHERE a.statement_id = e.statement_id AND a.source_ordinal = e.source_ordinal
            AND a.id > e.id AND a.outcome = 'APPLIED')
        AND NOT EXISTS (
            SELECT 1 FROM investory.bank_review_decision d
            WHERE d.statement_id = e.statement_id AND d.source_ordinal = e.source_ordinal)
        AND NOT EXISTS (
            SELECT 1 FROM investory.bank_spending_assignment a
            WHERE a.statement_id = e.statement_id AND a.source_ordinal = e.source_ordinal)
        ORDER BY e.statement_id, e.source_ordinal, e.id DESC
        """,
        rs -> {
          var result = new HashMap<String, String>();
          while (rs.next()) result.put(rs.getLong(1) + ":" + rs.getInt(2), rs.getString(3));
          return result;
        },
        portfolioId,
        LocalDate.of(year, 1, 1),
        LocalDate.of(year, 12, 31));
  }

  Map<String, String> ruleExplanations(long portfolioId, int year) {
    return jdbc.query(
        """
        SELECT DISTINCT ON (e.statement_id, e.source_ordinal)
               e.statement_id, e.source_ordinal, e.rule_ids, e.revision, e.explanation
        FROM investory.bank_spending_rule_application e
        JOIN investory.bank_ledger_transaction t USING (statement_id, source_ordinal)
        LEFT JOIN investory.bank_review_decision d USING (statement_id, source_ordinal)
        LEFT JOIN investory.bank_spending_assignment a USING (statement_id, source_ordinal)
        WHERE e.portfolio_id = ? AND t.booking_date BETWEEN ? AND ? AND e.outcome = 'APPLIED'
          AND (d.spending_rule_id IS NOT NULL OR a.rule_id IS NOT NULL)
        ORDER BY e.statement_id, e.source_ordinal, e.id DESC
        """,
        rs -> {
          var result = new HashMap<String, String>();
          while (rs.next()) {
            String provenance =
                rs.getString("revision") == null ? "Import rules " : "Historical preview, rules ";
            String explanation = rs.getString("explanation");
            result.put(
                rs.getLong("statement_id") + ":" + rs.getInt("source_ordinal"),
                provenance
                    + rs.getString("rule_ids")
                    + (explanation == null
                        ? " — previous rule conditions matched"
                        : " — " + explanation));
          }
          return result;
        },
        portfolioId,
        LocalDate.of(year, 1, 1),
        LocalDate.of(year, 12, 31));
  }

  static Rule match(
      List<Rule> rules,
      Set<String> ownedAccounts,
      String account,
      String title,
      BigDecimal signedAmount,
      String currency) {
    var facts = new RuleFacts(0, account, null, title, null, signedAmount, currency);
    return owned(facts, ownedAccounts) ? null : resolve(rules, facts).winner();
  }

  static Resolution resolve(List<Rule> rules, RuleFacts facts) {
    var matching = rules.stream().filter(rule -> matches(rule, facts)).toList();
    var priority =
        Comparator.comparing(Rule::evidenceTier).thenComparingInt(BankSpendingReview::specificity);
    var highest = matching.stream().max(priority).orElse(null);
    if (highest == null) return new Resolution(null, List.of(), List.of());
    var best =
        matching.stream()
            .filter(rule -> priority.compare(rule, highest) == 0)
            .sorted(Comparator.comparingLong(Rule::id))
            .toList();
    var ids = best.stream().map(Rule::id).toList();
    var winner = best.getFirst();
    for (var candidate : best.stream().skip(1).toList()) {
      if (different(winner.categoryId(), candidate.categoryId())
          || different(winner.treatment(), candidate.treatment())
          || different(winner.kind(), candidate.kind())
          || different(winner.rentalAssetId(), candidate.rentalAssetId())
          || different(winner.fundingPurpose(), candidate.fundingPurpose())) {
        return new Resolution(null, ids, ids);
      }
      winner =
          new Rule(
              winner.id(),
              coalesce(winner.categoryId(), candidate.categoryId()),
              winner.account(),
              winner.title(),
              coalesce(winner.treatment(), candidate.treatment()),
              winner.minimum(),
              winner.currency(),
              winner.conditions(),
              coalesce(winner.kind(), candidate.kind()),
              coalesce(winner.rentalAssetId(), candidate.rentalAssetId()),
              coalesce(winner.fundingPurpose(), candidate.fundingPurpose()));
    }
    return new Resolution(winner, ids, List.of());
  }

  private static boolean different(Object left, Object right) {
    return left != null && right != null && !left.equals(right);
  }

  private static <T> T coalesce(T first, T second) {
    return first == null ? second : first;
  }

  private static boolean matches(Rule rule, RuleFacts facts) {
    var conditions = rule.conditions();
    int sign = facts.amount().signum();
    var magnitude = facts.amount().abs();
    return rule.scoped()
        && sign != 0
        && (conditions.direction() != Direction.OUTGOING || sign < 0)
        && (conditions.direction() != Direction.INCOMING || sign > 0)
        && (conditions.sourceAccountId() == null
            || conditions.sourceAccountId() == facts.accountId())
        && (rule.account() == null
            || Objects.equals(
                normalizedAccount(rule.account()), normalizedAccount(facts.account())))
        && textMatches(
            conditions.counterparty(), facts.counterparty(), conditions.counterpartyMode())
        && textMatches(
            conditions.merchant() ? merchant(rule.title()) : matchingTitle(rule.title()),
            conditions.merchant() ? merchant(facts.title()) : matchingTitle(facts.title()),
            conditions.titleMode())
        && textMatches(conditions.operation(), facts.operation(), conditions.operationMode())
        && (rule.currency() == null || rule.currency().equals(facts.currency()))
        && (rule.minimum() == null
            || magnitude.compareTo(rule.minimum()) >= (conditions.minimumExclusive() ? 1 : 0))
        && (conditions.maximum() == null || magnitude.compareTo(conditions.maximum()) <= 0);
  }

  private static int specificity(Rule rule) {
    var c = rule.conditions();
    int predicates =
        (rule.account() == null ? 0 : 1)
            + (c.sourceAccountId() == null ? 0 : 1)
            + (c.direction() == Direction.EITHER ? 0 : 1)
            + (rule.currency() == null ? 0 : 1)
            + (rule.minimum() == null && c.maximum() == null ? 0 : 1)
            + (rule.title() == null ? 0 : 1)
            + (c.counterparty() == null ? 0 : 1)
            + (c.operation() == null ? 0 : 1);
    return predicates * 10
        + (rule.title() == null ? 0 : 2 - c.titleMode().ordinal())
        + (c.counterparty() == null ? 0 : 2 - c.counterpartyMode().ordinal())
        + (c.operation() == null ? 0 : 2 - c.operationMode().ordinal())
        + (rule.minimum() != null && c.maximum() != null ? 1 : 0);
  }

  private static boolean textMatches(String condition, String value, MatchMode mode) {
    if (condition == null) return true;
    var expected = normalizedTitle(condition);
    var actual = normalizedTitle(value);
    if (expected == null || actual == null) return false;
    return switch (mode) {
      case EXACT -> actual.equals(expected);
      case STARTS_WITH -> actual.startsWith(expected);
      case CONTAINS -> actual.contains(expected);
    };
  }

  private static String normalizedAccount(String value) {
    var normalized = normalizedText(value);
    return normalized == null ? null : MBankStatementParser.counterpartyAccount(normalized);
  }

  static String merchant(String value) {
    var title = matchingTitle(value);
    if (title == null) return null;
    return switch (title) {
      case "apple.com/bill", "itunes.com/bill" -> "apple.com/bill";
      case "spotify ab", "spotify premium" -> "spotify";
      default -> title;
    };
  }

  private static String matchingTitle(String value) {
    var title = normalizedTitle(value);
    return title == null
        ? null
        : title.replaceFirst(" (?:- )?(?:data|date)[: ]+\\d{4}-\\d{2}-\\d{2}$", "");
  }

  private static String normalizedTitle(String title) {
    var text = normalizedText(title);
    return text == null
        ? null
        : text.replace('ą', 'a')
            .replace('ć', 'c')
            .replace('ę', 'e')
            .replace('ł', 'l')
            .replace('ń', 'n')
            .replace('ó', 'o')
            .replace('ś', 's')
            .replace('ź', 'z')
            .replace('ż', 'z');
  }

  private static String normalizedText(String title) {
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
      boolean hasObservationEvidence,
      Function<Entry, BigDecimal> convert) {
    return monitor(
        budget,
        report,
        assignments,
        categoryNames,
        from,
        through,
        BigDecimal.valueOf(plannedMonths),
        includeAnnualExtras,
        hasObservationEvidence,
        convert);
  }

  static SpendingComparisonReader.Comparison monitor(
      SpendingBudget budget,
      Report report,
      Map<EntryId, Assignment> assignments,
      Map<Long, String> categoryNames,
      LocalDate from,
      LocalDate through,
      BigDecimal months,
      boolean includeAnnualExtras,
      boolean hasObservationEvidence,
      Function<Entry, BigDecimal> convert) {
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
    var extraPurposes = new LinkedHashMap<Long, Bucket>();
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
    boolean observed = hasObservationEvidence;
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
      boolean estimated = booking.kind().estimated();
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
      boolean needsAssignment = false;
      for (var allocation : amounts.entrySet()) {
        var assignment = assignments.get(allocation.getKey());
        Bucket bucket;
        if (missingAssignment(assignment)) {
          bucket = unassigned;
          needsAssignment = true;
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
        if (bucket != unassigned) bucket.bookings++;
        if (bucket == extras) {
          var purpose =
              extraPurposes.computeIfAbsent(
                  assignment.categoryId(),
                  id ->
                      new Bucket(
                          id,
                          id == null ? "Uncategorized" : categoryNames.getOrDefault(id, "Other"),
                          id == null ? "ANNUAL_EXTRA_UNCATEGORIZED" : "ANNUAL_EXTRA",
                          null));
          purpose.bookings++;
          if (converted == null) purpose.missing(estimated);
          else purpose.add(converted.get(allocation.getKey()).negate(), estimated);
        }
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
      if (needsAssignment) unassigned.bookings++;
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
        observed,
        List.of(),
        null,
        null,
        null,
        extraPurposes.values().stream().map(bucket -> bucket.row(hasObservations, bucket)).toList(),
        List.of(),
        0);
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
    private boolean bookedEvidence;

    Bucket(Long categoryId, String label, String drillDownBucket, BigDecimal planned) {
      this.categoryId = categoryId;
      this.label = label;
      this.drillDownBucket = drillDownBucket;
      this.planned = planned;
    }

    void add(BigDecimal amount, boolean estimate) {
      if (estimate) estimated = estimated.add(amount);
      else {
        actual = actual.add(amount);
        bookedEvidence = true;
      }
    }

    void missing(boolean estimate) {
      if (estimate) estimatedMissing = true;
      else {
        actualMissing = true;
        bookedEvidence = true;
      }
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
        return new Row(categoryId, label, planned, null, null, null, null, 0, false, null);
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
          bookedEvidence,
          drillDownBucket);
    }
  }

  private static Treatment treatment(String value) {
    return value == null ? null : Treatment.valueOf(value);
  }

  private static String name(Enum<?> value) {
    return value == null ? null : value.name();
  }

  private static <T extends Enum<T>> T enumValue(String value, Class<T> type) {
    return value == null ? null : Enum.valueOf(type, value);
  }

  static final List<Kind> RULE_KINDS =
      List.of(
          Kind.INCOME,
          Kind.SPENDING,
          Kind.TAX,
          Kind.EXCEPTIONAL,
          Kind.INVESTMENT_FUNDING,
          Kind.FX_EXCHANGE,
          Kind.RENTAL_RECEIPT,
          Kind.RENTAL_COST,
          Kind.BUSINESS_FUNDING,
          Kind.CASH_WITHDRAWAL,
          Kind.REVIEW);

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
      return treatment != null && (treatment != Treatment.RECURRING || categoryId != null);
    }
  }

  public record Rule(
      long id,
      Long categoryId,
      String account,
      String title,
      Treatment treatment,
      BigDecimal minimum,
      String currency,
      Conditions conditions,
      Kind kind,
      Long rentalAssetId,
      FundingPurpose fundingPurpose) {
    Rule(
        long id,
        long categoryId,
        String account,
        String title,
        Treatment treatment,
        BigDecimal minimum,
        String currency) {
      this(
          id,
          categoryId,
          account,
          title,
          treatment,
          minimum,
          currency,
          new Conditions(
              Direction.OUTGOING,
              null,
              null,
              MatchMode.EXACT,
              MatchMode.EXACT,
              false,
              null,
              MatchMode.EXACT,
              null),
          null,
          null,
          null);
    }

    private boolean exactTitle() {
      return title != null && conditions.titleMode() == MatchMode.EXACT && !conditions.merchant();
    }

    private boolean exactOperation() {
      return conditions.operation() != null && conditions.operationMode() == MatchMode.EXACT;
    }

    private boolean hasRegisteredPurposeEvidence() {
      return (account != null || conditions.sourceAccountId() != null)
          && (exactTitle() || exactOperation());
    }

    public boolean scoped() {
      if (conditions.registeredPurpose() != null) return hasRegisteredPurposeEvidence();
      return (account != null && (exactTitle() || exactOperation()))
          || (conditions.sourceAccountId() != null && exactOperation())
          || (conditions.direction() != Direction.EITHER
              && conditions.counterparty() != null
              && conditions.counterpartyMode() == MatchMode.EXACT
              && title != null
              && exactOperation());
    }

    private EvidenceTier evidenceTier() {
      if (conditions.registeredPurpose() != null) return EvidenceTier.REGISTERED_PURPOSE;
      if (account != null && exactTitle() && minimum == null && conditions.maximum() == null) {
        return EvidenceTier.EXACT_ACCOUNT_TITLE;
      }
      return EvidenceTier.SCOPED_RULE;
    }

    public String explanation() {
      var facts = new ArrayList<String>();
      var c = conditions;
      if (c.direction() != Direction.EITHER) {
        facts.add(c.direction().name().toLowerCase(Locale.ROOT) + " direction");
      }
      if (account != null) facts.add("counterparty account");
      if (c.sourceAccountId() != null) facts.add("statement account");
      if (c.counterparty() != null) facts.add("counterparty name");
      if (title != null) facts.add(c.merchant() ? "merchant alias" : "normalized title");
      if (c.operation() != null) facts.add("statement operation");
      if (currency != null) facts.add(currency + " currency");
      if (minimum != null) {
        facts.add("amount " + (c.minimumExclusive() ? "> " : "≥ ") + minimum.toPlainString());
      }
      if (c.maximum() != null) facts.add("amount ≤ " + c.maximum().toPlainString());
      String tier =
          switch (evidenceTier()) {
            case REGISTERED_PURPOSE -> "Registered account/purpose";
            case EXACT_ACCOUNT_TITLE -> "Exact account and title";
            case SCOPED_RULE -> "Scoped rule";
          };
      return tier
          + " matched "
          + String.join(", ", facts)
          + (c.registeredPurpose() == null ? "" : ". Recorded purpose: " + c.registeredPurpose());
    }
  }

  private enum EvidenceTier {
    SCOPED_RULE,
    EXACT_ACCOUNT_TITLE,
    REGISTERED_PURPOSE
  }

  public enum Direction {
    OUTGOING,
    INCOMING,
    EITHER
  }

  public enum MatchMode {
    EXACT,
    STARTS_WITH,
    CONTAINS
  }

  public record Conditions(
      Direction direction,
      Long sourceAccountId,
      String counterparty,
      MatchMode counterpartyMode,
      MatchMode titleMode,
      boolean merchant,
      String operation,
      MatchMode operationMode,
      BigDecimal maximum,
      boolean minimumExclusive,
      String registeredPurpose) {
    Conditions(
        Direction direction,
        Long sourceAccountId,
        String counterparty,
        MatchMode counterpartyMode,
        MatchMode titleMode,
        boolean merchant,
        String operation,
        MatchMode operationMode,
        BigDecimal maximum) {
      this(
          direction,
          sourceAccountId,
          counterparty,
          counterpartyMode,
          titleMode,
          merchant,
          operation,
          operationMode,
          maximum,
          false,
          null);
    }
  }

  record RuleFacts(
      long accountId,
      String account,
      String counterparty,
      String title,
      String operation,
      BigDecimal amount,
      String currency) {
    static RuleFacts from(LedgerTransaction row) {
      var tx = row.transaction();
      return new RuleFacts(
          row.accountId(),
          tx.counterpartyAccount(),
          tx.counterpartyName(),
          row.title(),
          tx.remittanceInformation(),
          tx.amount(),
          tx.currency());
    }
  }

  record Resolution(Rule winner, List<Long> ruleIds, List<Long> conflicts) {}

  public record RuleForm(
      Long categoryId,
      String account,
      String title,
      Treatment treatment,
      BigDecimal minimum,
      String currency,
      Direction direction,
      Long sourceAccountId,
      String counterpartyName,
      MatchMode counterpartyMode,
      MatchMode titleMode,
      Boolean merchant,
      String operation,
      MatchMode operationMode,
      BigDecimal maximum,
      Kind economicKind,
      Long ruleRentalAssetId,
      FundingPurpose ruleFundingPurpose,
      Boolean minimumExclusive,
      String registeredPurpose) {}

  public record RulePreview(
      Rule rule,
      List<EntryId> matches,
      Map<String, BigDecimal> totals,
      int conflicts,
      List<PreviewRow> details,
      String revision) {}

  public record PreviewRow(
      String key,
      LocalDate date,
      String title,
      BigDecimal amount,
      String currency,
      Kind kind,
      Decision decision,
      Assignment assignment,
      String status) {}

  private record ActiveRuleKey(
      long accountId,
      String currency,
      String merchant,
      String counterparty,
      String counterpartyAccount,
      List<Long> ruleIds,
      Rule winner) {}

  public record ActiveRuleGroup(
      String revision,
      long accountId,
      String currency,
      String merchant,
      String counterparty,
      List<String> evidence,
      List<Long> ruleIds,
      Rule proposed,
      List<ActiveRuleRow> rows,
      List<EntryId> eligible,
      BigDecimal gross,
      BigDecimal net) {}

  public record ActiveRuleRow(
      EntryId id,
      LocalDate date,
      String title,
      BigDecimal amount,
      Kind kind,
      Decision decision,
      Assignment assignment,
      String status) {}
}
