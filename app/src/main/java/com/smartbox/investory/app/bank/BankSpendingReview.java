package com.smartbox.investory.app.bank;

import com.smartbox.investory.integrations.bank.MBankStatementParser;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Report;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.SpendingBudget;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
      if (categoryId == null && treatment == null) {
        jdbc.update(
            """
            DELETE FROM investory.bank_spending_assignment
            WHERE portfolio_id = ? AND statement_id = ? AND source_ordinal = ?
            """,
            portfolioId,
            entry.statementId(),
            entry.sourceOrdinal());
      } else {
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
    jdbc.update(
        """
        INSERT INTO investory.bank_spending_rule
            (portfolio_id, category_id, account_match, title_match, treatment, minimum_amount, currency)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        """,
        portfolioId,
        categoryId,
        accountMatch,
        titleMatch,
        name(treatment),
        minimum,
        minimum == null ? null : currency);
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

  static Actuals actuals(
      Report report,
      Map<EntryId, Decision> decisions,
      Map<EntryId, Assignment> assignments,
      String currency) {
    var recurring = new HashMap<Long, BigDecimal>();
    var extras = new HashMap<Long, BigDecimal>();
    BigDecimal unmapped = BigDecimal.ZERO;
    int unmappedCount = 0;
    int foreign = 0;
    for (var booking : report.bookings()) {
      var entry = booking.entry();
      var original =
          switch (booking.kind()) {
            case SPENDING -> entry.id();
            case REFUND, REIMBURSEMENT, REVERSAL -> decisions.get(entry.id()).related();
            default -> null;
          };
      if (original == null) continue;
      if (!entry.currency().equals(currency)) {
        foreign++;
        continue;
      }
      var assignment = assignments.get(original);
      BigDecimal amount = entry.amount().negate();
      if (assignment == null || assignment.categoryId() == null || assignment.treatment() == null) {
        unmapped = unmapped.add(amount);
        unmappedCount++;
      } else {
        var bucket = assignment.treatment() == Treatment.RECURRING ? recurring : extras;
        bucket.merge(assignment.categoryId(), amount, BigDecimal::add);
      }
    }
    return new Actuals(recurring, extras, unmapped, unmappedCount, foreign);
  }

  static Comparison compare(
      SpendingBudget budget, Actuals actuals, Map<Long, String> categoryNames) {
    var planned = new LinkedHashMap<Long, ComparisonRow>();
    for (var group : budget.groups()) {
      planned.merge(
          group.categoryId(),
          new ComparisonRow(
              group.name(),
              group.categoryName(),
              actuals.recurring().get(group.categoryId()),
              group.monthlyAmount().multiply(BigDecimal.valueOf(12))),
          (left, right) ->
              new ComparisonRow(
                  left.label() + " / " + right.label(),
                  left.category(),
                  left.actual(),
                  left.budget().add(right.budget())));
    }
    var rows = new ArrayList<>(planned.values());
    actuals.recurring().keySet().stream()
        .sorted()
        .filter(id -> !planned.containsKey(id))
        .forEach(
            id ->
                rows.add(
                    new ComparisonRow(
                        categoryNames.get(id),
                        categoryNames.get(id),
                        actuals.recurring().get(id),
                        null)));
    BigDecimal extras =
        actuals.extras().isEmpty()
            ? null
            : actuals.extras().values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    return new Comparison(budget.planName(), rows, extras, budget.annualExtras(), actuals);
  }

  private static Treatment treatment(String value) {
    return value == null ? null : Treatment.valueOf(value);
  }

  private static String name(Treatment treatment) {
    return treatment == null ? null : treatment.name();
  }

  public enum Treatment {
    RECURRING("Recurring"),
    ANNUAL_EXTRA("Annual extra");

    private final String label;

    Treatment(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }
  }

  public record Category(long id, String name) {}

  public record Assignment(Long categoryId, Treatment treatment, Long ruleId) {}

  public record Rule(
      long id,
      long categoryId,
      String account,
      String title,
      Treatment treatment,
      BigDecimal minimum,
      String currency) {}

  public record Actuals(
      Map<Long, BigDecimal> recurring,
      Map<Long, BigDecimal> extras,
      BigDecimal unmappedAmount,
      int unmappedCount,
      int otherCurrencyCount) {}

  public record ComparisonRow(
      String label, String category, BigDecimal actual, BigDecimal budget) {}

  public record Comparison(
      String planName,
      List<ComparisonRow> rows,
      BigDecimal extraActual,
      BigDecimal extraBudget,
      Actuals actuals) {}

  private record Candidate(int ordinal, Rule rule) {}
}
