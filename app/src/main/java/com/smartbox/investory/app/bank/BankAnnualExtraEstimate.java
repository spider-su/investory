package com.smartbox.investory.app.bank;

import com.smartbox.investory.integrations.bank.BankStatementLedger.LedgerTransaction;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

final class BankAnnualExtraEstimate {
  private BankAnnualExtraEstimate() {}

  record Item(int year, Long sourceAccountId, BigDecimal amount, String evidence) {
    Item(int year, long sourceAccountId, BigDecimal amount, String evidence) {
      this(year, Long.valueOf(sourceAccountId), amount, evidence);
    }

    Item {
      if (year < 1900
          || year > 2200
          || (sourceAccountId != null && sourceAccountId <= 0)
          || amount == null
          || amount.signum() <= 0
          || amount.scale() > 2
          || (long) amount.precision() - amount.scale() > 18
          || evidence == null
          || evidence.isBlank()
          || evidence.length() > 500) {
        throw new IllegalArgumentException("Invalid annual travel estimate evidence");
      }
      amount = amount.setScale(2);
    }
  }

  record Action(Item item, boolean supersedeManual) {
    Action {
      if (item == null) throw new IllegalArgumentException("Annual travel estimate required");
    }
  }

  record Observation(Item item, boolean covered) {}

  record Change(Observation before, Observation proposed) {}

  static Observation observe(
      Item item, Map<Long, Integer> coverage, List<LedgerTransaction> ledgerRows) {
    return new Observation(
        item,
        item.sourceAccountId() != null
            && (coverage.getOrDefault(item.sourceAccountId(), 0) > 0
                || ledgerRows.stream()
                    .anyMatch(
                        row ->
                            Objects.equals(row.accountId(), item.sourceAccountId())
                                && row.transaction().bookingDate().getYear() == item.year())));
  }

  static Optional<Observation> read(
      JdbcTemplate jdbc,
      long portfolioId,
      int year,
      Map<Long, Integer> coverage,
      List<LedgerTransaction> ledgerRows) {
    return jdbc
        .query(
            """
            SELECT e.source_account_id, e.amount, e.evidence
            FROM investory.bank_review_annual_travel_estimate e
            LEFT JOIN investory.bank_ledger_account a
              ON a.id = e.source_account_id AND a.profile_id = e.portfolio_id
            WHERE e.portfolio_id = ? AND e.estimate_year = ?
              AND (e.source_account_id IS NULL OR a.id IS NOT NULL)
            """,
            (rs, n) ->
                new Item(
                    year,
                    rs.getObject("source_account_id", Long.class),
                    rs.getBigDecimal("amount"),
                    rs.getString("evidence")),
            portfolioId,
            year)
        .stream()
        .findFirst()
        .map(item -> observe(item, coverage, ledgerRows));
  }

  static void save(JdbcTemplate jdbc, long portfolioId, Item item) {
    jdbc.update(
        """
        INSERT INTO investory.bank_review_annual_travel_estimate
          (portfolio_id, estimate_year, source_account_id, amount, evidence)
        VALUES (?, ?, ?, ?, ?)
        ON CONFLICT (portfolio_id, estimate_year) DO UPDATE SET
          source_account_id = EXCLUDED.source_account_id,
          amount = EXCLUDED.amount,
          evidence = EXCLUDED.evidence
        """,
        portfolioId,
        item.year(),
        item.sourceAccountId(),
        item.amount(),
        item.evidence());
  }
}
