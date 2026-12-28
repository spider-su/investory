package com.smartbox.investory.integrations.bank;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
  public long registerAccount(long profileId, String externalAccountId, String currency) {
    if (externalAccountId == null
        || externalAccountId.isBlank()
        || externalAccountId.length() > 128
        || currency == null
        || !currency.matches("[A-Z]{3}")) {
      throw new IllegalArgumentException("Bank account identifier and currency are required");
    }
    String account = MBankStatementParser.counterpartyAccount(externalAccountId);
    var existing =
        jdbc
            .query(
                """
                SELECT id, external_account_id, currency FROM investory.bank_ledger_account
                WHERE profile_id = ?
                """,
                (rs, index) ->
                    new Account(
                        rs.getLong("id"),
                        rs.getString("external_account_id"),
                        rs.getString("currency")),
                profileId)
            .stream()
            .filter(candidate -> account.equals(candidate.externalAccountId()))
            .toList();
    if (existing.size() > 1) {
      throw new IllegalArgumentException(
          "Multiple registered bank accounts match this identifier for profile");
    }
    if (!existing.isEmpty()) {
      return registeredAccountId(
          existing.getFirst().id(), existing.getFirst().currency(), currency);
    }
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_account (profile_id, external_account_id, currency)
        VALUES (?, ?, ?) ON CONFLICT (profile_id, external_account_id) DO NOTHING
        """,
        profileId,
        account,
        currency);
    return jdbc.query(
            """
            SELECT id, currency FROM investory.bank_ledger_account
            WHERE profile_id = ? AND external_account_id = ?
            """,
            (rs, index) ->
                registeredAccountId(rs.getLong("id"), rs.getString("currency"), currency),
            profileId,
            account)
        .getFirst();
  }

  private static long registeredAccountId(long id, String storedCurrency, String currency) {
    if (!currency.equals(storedCurrency)) {
      throw new IllegalArgumentException("Bank account is registered with another currency");
    }
    return id;
  }

  @Transactional(readOnly = true)
  public List<Account> accounts(long profileId) {
    return jdbc.query(
        """
        SELECT a.id, a.external_account_id, a.currency, r.display_name, r.role,
               COALESCE(r.expects_statements, true) AS expects_statements
        FROM investory.bank_ledger_account a
        LEFT JOIN investory.bank_ledger_account_review r ON r.account_id = a.id
        WHERE a.profile_id = ? ORDER BY a.id
        """,
        (rs, index) -> {
          String role = rs.getString("role");
          return new Account(
              rs.getLong("id"),
              rs.getString("external_account_id"),
              rs.getString("currency"),
              rs.getString("display_name"),
              role == null ? null : AccountRole.valueOf(role),
              rs.getBoolean("expects_statements"));
        },
        profileId);
  }

  @Transactional
  public void configureAccount(
      long profileId,
      long accountId,
      String displayName,
      AccountRole role,
      boolean expectsStatements) {
    int updated =
        jdbc.update(
            """
            INSERT INTO investory.bank_ledger_account_review
                (account_id, display_name, role, expects_statements)
            SELECT id, ?, ?, ? FROM investory.bank_ledger_account
            WHERE profile_id = ? AND id = ?
            ON CONFLICT (account_id) DO UPDATE SET
                display_name = EXCLUDED.display_name,
                role = EXCLUDED.role,
                expects_statements = EXCLUDED.expects_statements
            """,
            displayName == null || displayName.isBlank() ? null : displayName.strip(),
            role == null ? null : role.name(),
            expectsStatements,
            profileId,
            accountId);
    if (updated == 0) {
      throw new IllegalArgumentException("Unknown bank account for profile");
    }
  }

  @Transactional(readOnly = true)
  public Map<Long, Integer> statementCoverage(long profileId, LocalDate from, LocalDate through) {
    return jdbc.query(
        """
        SELECT a.id,
               COALESCE(SUM(LEAST(s.period_end, ?) - GREATEST(s.period_start, ?) + 1)
                        FILTER (WHERE s.id IS NOT NULL), 0) AS covered_days
        FROM investory.bank_ledger_account a
        LEFT JOIN investory.bank_ledger_statement s
          ON s.account_id = a.id AND s.verified_coverage AND s.period_end >= ? AND s.period_start <= ?
        WHERE a.profile_id = ?
        GROUP BY a.id
        """,
        rs -> {
          var coverage = new HashMap<Long, Integer>();
          while (rs.next()) coverage.put(rs.getLong("id"), rs.getInt("covered_days"));
          return Map.copyOf(coverage);
        },
        through,
        from,
        from,
        through,
        profileId);
  }

  @Transactional(readOnly = true)
  public List<CoverageWindow> statementCoverageWindows(
      long profileId, LocalDate from, LocalDate through) {
    return jdbc.query(
        """
        SELECT a.id AS account_id, s.id AS statement_id,
               GREATEST(s.period_start, ?) AS covered_from, LEAST(s.period_end, ?) AS covered_through
        FROM investory.bank_ledger_account a
        JOIN investory.bank_ledger_statement s ON s.account_id = a.id
        WHERE a.profile_id = ? AND s.verified_coverage AND s.period_end >= ? AND s.period_start <= ?
        ORDER BY a.id, s.period_start, s.id
        """,
        (rs, index) ->
            new CoverageWindow(
                rs.getLong("account_id"), rs.getLong("statement_id"),
                rs.getObject("covered_from", LocalDate.class),
                    rs.getObject("covered_through", LocalDate.class)),
        from,
        through,
        profileId,
        from,
        through);
  }

  public List<LedgerTransaction> transactions(long profileId, LocalDate from, LocalDate through) {
    return jdbc.query(
        """
        SELECT a.id AS account_id, a.external_account_id, a.currency, s.id, s.source_sha256,
               t.source_ordinal, t.booking_date, t.operation_date, t.description, t.title,
               t.signed_amount, t.balance_after, t.counterparty_name, t.counterparty_account,
               t.counterparty_account_raw
        FROM investory.bank_ledger_account a
        JOIN investory.bank_ledger_statement s ON s.account_id = a.id
        JOIN investory.bank_ledger_transaction t ON t.statement_id = s.id
        WHERE a.profile_id = ? AND t.booking_date BETWEEN ? AND ?
        ORDER BY t.booking_date, s.id, t.source_ordinal
        """,
        (rs, index) -> {
          long statementId = rs.getLong("id");
          int ordinal = rs.getInt("source_ordinal");
          var transaction =
              new ExternalBankTransaction(
                  BankDataProvider.CSV,
                  MBankStatementParser.counterpartyAccount(rs.getString("external_account_id")),
                  statementId + ":" + ordinal,
                  rs.getObject("booking_date", LocalDate.class),
                  rs.getObject("operation_date", LocalDate.class),
                  null,
                  rs.getBigDecimal("signed_amount"),
                  rs.getString("currency"),
                  rs.getString("counterparty_name"),
                  MBankStatementParser.counterpartyAccount(rs.getString("counterparty_account")),
                  rs.getString("description"),
                  null,
                  rs.getString("source_sha256"));
          return new LedgerTransaction(
              statementId,
              ordinal,
              rs.getLong("account_id"),
              transaction,
              rs.getString("title"),
              rs.getString("counterparty_account_raw"),
              rs.getBigDecimal("balance_after"));
        },
        profileId,
        from,
        through);
  }

  @Transactional
  public long importStatement(long profileId, long accountId, byte[] source) {
    return importWithStatus(profileId, accountId, source).statementId();
  }

  @Transactional
  public ImportResult importWithStatus(long profileId, long accountId, byte[] source) {
    // Serialize imports for this account, including overlap and adjacent balance checks.
    Account account =
        jdbc
            .query(
                """
                SELECT external_account_id, currency FROM investory.bank_ledger_account
                WHERE profile_id = ? AND id = ? FOR UPDATE
                """,
                (rs, index) -> new Account(accountId, rs.getString(1), rs.getString(2)),
                profileId,
                accountId)
            .stream()
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown bank account for profile"));
    var statement = parser.parse(source);
    if (!account.currency().equals(statement.currency())) {
      throw new IllegalArgumentException("Statement currency differs from the bank account");
    }
    if (!account.externalAccountId().equals(statement.account())) {
      throw new IllegalArgumentException("Statement must declare the selected bank account");
    }
    LocalDate from = statement.from();
    LocalDate through = statement.through();
    if (from == null || through == null || from.getYear() < 1 || through.getYear() > 9999) {
      throw new IllegalArgumentException("Statement must declare a valid inclusive period");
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
        return new ImportResult(stored.id(), false, statement.transactions().size(), from, through);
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
                     closing_balance, transaction_count, verified_coverage)
                VALUES (?, ?, ?, ?, ?, ?, ?, true) RETURNING id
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
               signed_amount, balance_after, counterparty_account, title, counterparty_name,
               counterparty_account_raw)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
            ps.setString(8, transaction.counterpartyAccount());
            ps.setString(9, transaction.title());
            ps.setString(10, transaction.counterpartyName());
            ps.setString(11, transaction.rawCounterpartyAccount());
          });
    }
    return new ImportResult(id, true, statement.transactions().size(), from, through);
  }

  public record ImportResult(
      long statementId,
      boolean newlyImported,
      int bookingCount,
      LocalDate from,
      LocalDate through) {}

  public enum AccountRole {
    MAIN,
    EVERYDAY_SPENDING,
    SAVINGS,
    INVESTMENT,
    FAMILY,
    EXTERNAL
  }

  public record Account(
      long id,
      String externalAccountId,
      String currency,
      String displayName,
      AccountRole role,
      boolean expectsStatements) {
    public Account {
      externalAccountId = MBankStatementParser.counterpartyAccount(externalAccountId);
    }

    public Account(long id, String externalAccountId, String currency) {
      this(id, externalAccountId, currency, null, null, true);
    }
  }

  public record CoverageWindow(
      long accountId, long statementId, LocalDate from, LocalDate through) {}

  public record LedgerTransaction(
      long statementId,
      int sourceOrdinal,
      long accountId,
      ExternalBankTransaction transaction,
      String title,
      String rawCounterpartyAccount,
      BigDecimal balanceAfter) {}

  private record StoredStatement(
      long id,
      String checksum,
      LocalDate from,
      LocalDate through,
      BigDecimal opening,
      BigDecimal closing) {}
}
