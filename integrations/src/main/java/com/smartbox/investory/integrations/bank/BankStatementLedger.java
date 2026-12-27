package com.smartbox.investory.integrations.bank;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Objects;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BankStatementLedger {

  private final JdbcTemplate jdbc;
  private final MBankStatementParser parser = new MBankStatementParser();

  public BankStatementLedger(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Transactional
  public long importStatement(
      long profileId, long accountId, LocalDate from, LocalDate through, byte[] source) {
    if (from == null || through == null || from.isAfter(through)) {
      throw new IllegalArgumentException("An inclusive statement period is required");
    }
    // Serialize imports for this account, including overlap and adjacent balance checks.
    String currency =
        jdbc
            .query(
                """
                SELECT currency FROM investory.bank_ledger_account
                WHERE profile_id = ? AND id = ? FOR UPDATE
                """,
                (rs, index) -> rs.getString(1),
                profileId,
                accountId)
            .stream()
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown bank account for profile"));
    var statement = parser.parse(source);
    if (!currency.equals(statement.currency())) {
      throw new IllegalArgumentException("Statement currency differs from the bank account");
    }
    if (statement.transactions().stream()
        .anyMatch(t -> t.bookingDate().isBefore(from) || t.bookingDate().isAfter(through))) {
      throw new IllegalArgumentException("Booking date outside the statement period");
    }

    var nearby =
        jdbc.query(
            """
            SELECT id, source_sha256, period_start, period_end, opening_balance, closing_balance
            FROM investory.bank_ledger_statement
            WHERE account_id = ? AND (
                source_sha256 = ? OR (period_start <= ? AND period_end >= ?))
            """,
            (rs, index) ->
                new StoredStatement(
                    rs.getLong("id"),
                    rs.getString("source_sha256"),
                    rs.getObject("period_start", LocalDate.class),
                    rs.getObject("period_end", LocalDate.class),
                    rs.getBigDecimal("opening_balance"),
                    rs.getBigDecimal("closing_balance")),
            accountId,
            statement.checksum(),
            through.plusDays(1),
            from.minusDays(1));
    for (var stored : nearby) {
      if (stored.checksum().equals(statement.checksum())) {
        if (!stored.from().equals(from) || !stored.through().equals(through)) {
          throw new IllegalArgumentException("This file was already imported with another period");
        }
        return stored.id();
      }
      if (!stored.from().isAfter(through) && !stored.through().isBefore(from)) {
        throw new IllegalArgumentException("Statement overlaps an existing import");
      }
      if ((stored.through().isBefore(from)
              && stored.closing().compareTo(statement.openingBalance()) != 0)
          || (stored.from().isAfter(through)
              && stored.opening().compareTo(statement.closingBalance()) != 0)) {
        throw new IllegalArgumentException("Adjacent statement balances do not reconcile");
      }
    }

    long id =
        Objects.requireNonNull(
            jdbc.queryForObject(
                """
                INSERT INTO investory.bank_ledger_statement
                    (account_id, source_sha256, period_start, period_end, opening_balance,
                     closing_balance, transaction_count)
                VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
                """,
                Long.class,
                accountId,
                statement.checksum(),
                from,
                through,
                statement.openingBalance(),
                statement.closingBalance(),
                statement.transactions().size()));
    var transactions = statement.transactions();
    if (!transactions.isEmpty()) {
      jdbc.batchUpdate(
          """
          INSERT INTO investory.bank_ledger_transaction
              (statement_id, source_ordinal, booking_date, operation_date, description,
               signed_amount, balance_after)
          VALUES (?, ?, ?, ?, ?, ?, ?)
          """,
          IntStream.range(0, transactions.size()).boxed().toList(),
          500,
          (ps, index) -> {
            var transaction = transactions.get(index);
            ps.setLong(1, id);
            ps.setInt(2, index + 1);
            ps.setObject(3, transaction.bookingDate());
            ps.setObject(4, transaction.operationDate());
            ps.setString(5, transaction.description());
            ps.setBigDecimal(6, transaction.amount());
            ps.setBigDecimal(7, transaction.balanceAfter());
          });
    }
    return id;
  }

  private record StoredStatement(
      long id,
      String checksum,
      LocalDate from,
      LocalDate through,
      BigDecimal opening,
      BigDecimal closing) {}
}
