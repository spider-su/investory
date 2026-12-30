package com.smartbox.investory.integrations.bank;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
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
        SELECT a.id, COALESCE((
            SELECT SUM(upper(r.span) - lower(r.span))
            FROM unnest((
                SELECT range_agg(daterange(GREATEST(s.period_start, ?), LEAST(s.period_end, ?), '[]'))
                FROM investory.bank_ledger_statement s
                WHERE s.account_id = a.id AND s.verified_coverage
                  AND s.period_end >= ? AND s.period_start <= ?
            )) AS r(span)
        ), 0) AS covered_days
        FROM investory.bank_ledger_account a
        WHERE a.profile_id = ?
        """,
        rs -> {
          var coverage = new HashMap<Long, Integer>();
          while (rs.next()) coverage.put(rs.getLong("id"), rs.getInt("covered_days"));
          return Map.copyOf(coverage);
        },
        from,
        through,
        from,
        through,
        profileId);
  }

  @Transactional(readOnly = true)
  public List<CoverageWindow> statementCoverageWindows(
      long profileId, LocalDate from, LocalDate through) {
    return verifiedStatementWindows(profileId, from, through).stream()
        .map(
            window ->
                new CoverageWindow(
                    window.accountId(),
                    window.statementId(),
                    window.from().isBefore(from) ? from : window.from(),
                    window.through().isAfter(through) ? through : window.through()))
        .toList();
  }

  @Transactional(readOnly = true)
  public List<CoverageWindow> verifiedStatementWindows(
      long profileId, LocalDate from, LocalDate through) {
    return jdbc.query(
        """
        SELECT a.id AS account_id, s.id AS statement_id, s.period_start, s.period_end
        FROM investory.bank_ledger_account a
        JOIN investory.bank_ledger_statement s ON s.account_id = a.id
        WHERE a.profile_id = ? AND s.verified_coverage AND s.period_end >= ? AND s.period_start <= ?
        ORDER BY a.id, s.period_start, s.id
        """,
        (rs, index) ->
            new CoverageWindow(
                rs.getLong("account_id"), rs.getLong("statement_id"),
                rs.getObject("period_start", LocalDate.class),
                    rs.getObject("period_end", LocalDate.class)),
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
  public ImportResult importWithStatus(long profileId, Long accountId, byte[] source) {
    return importStatement(profileId, accountId, source, null).result();
  }

  @Transactional
  public ImportAttempt confirmImport(
      long profileId, Long accountId, byte[] source, String revision) {
    return importStatement(profileId, accountId, source, Objects.requireNonNull(revision));
  }

  private ImportAttempt importStatement(
      long profileId, Long accountId, byte[] source, String revision) {
    var statement = parser.parse(source);
    var account = resolveAccount(profileId, accountId, statement);
    // Serialize writes before reading evidence for overlapping or adjacent periods.
    jdbc.queryForObject(
        "SELECT id FROM investory.bank_ledger_account WHERE profile_id = ? AND id = ? FOR UPDATE",
        Long.class,
        profileId,
        account.id());
    var plan = planImport(account.id(), statement);
    if (revision != null) {
      var preview = preview(account, statement, plan);
      if (!revision.equals(preview.revision())) {
        return new ImportAttempt(null, preview);
      }
    }
    var from = statement.from();
    var through = statement.through();
    if (plan.existingId() != null) {
      return new ImportAttempt(
          new ImportResult(
              plan.existingId(), false, statement.transactions().size(), 0, from, through),
          null);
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
                account.id(),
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
          plan.newOrdinals(),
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
    jdbc.batchUpdate(
        """
        INSERT INTO investory.bank_ledger_duplicate_booking
            (statement_id, source_ordinal, canonical_statement_id, canonical_source_ordinal)
        VALUES (?, ?, ?, ?)
        """,
        plan.duplicates().entrySet(),
        500,
        (ps, duplicate) -> {
          ps.setLong(1, id);
          ps.setInt(2, duplicate.getKey() + 1);
          ps.setLong(3, duplicate.getValue().statementId());
          ps.setInt(4, duplicate.getValue().ordinal());
        });
    return new ImportAttempt(
        new ImportResult(
            id, true, statement.transactions().size(), plan.newOrdinals().size(), from, through),
        null);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ImportPreview previewImport(long profileId, Long accountId, byte[] source) {
    var statement = parser.parse(source);
    var account = resolveAccount(profileId, accountId, statement);
    return preview(account, statement, planImport(account.id(), statement));
  }

  private static ImportPreview preview(
      Account account, MBankStatementParser.Statement statement, ImportPlan plan) {
    int newBookings = plan.newOrdinals().size();
    var revision =
        statement.checksum()
            + ":"
            + account.id()
            + ":"
            + plan.existingId()
            + ":"
            + plan.newOrdinals()
            + ":"
            + plan.duplicates().entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
    return new ImportPreview(
        account.id(),
        account.displayName(),
        account.currency(),
        statement.from(),
        statement.through(),
        newBookings,
        statement.transactions().size() - newBookings,
        MBankStatementParser.checksum(revision.getBytes(StandardCharsets.UTF_8)));
  }

  private Account resolveAccount(
      long profileId, Long accountId, MBankStatementParser.Statement statement) {
    if (statement.account() == null) {
      throw new IllegalArgumentException("Statement must declare its bank account");
    }
    var candidates =
        accounts(profileId).stream()
            .filter(account -> accountId == null || account.id() == accountId)
            .filter(account -> account.externalAccountId().equals(statement.account()))
            .toList();
    if (candidates.isEmpty()) {
      throw new IllegalArgumentException(
          accountId == null
              ? "Statement account is not registered in this portfolio"
              : "Statement does not match the selected account in this portfolio");
    }
    if (candidates.size() > 1) {
      throw new IllegalArgumentException("Select which registered account to use");
    }
    var account = candidates.getFirst();
    if (!account.currency().equals(statement.currency())) {
      throw new IllegalArgumentException("Statement currency differs from the bank account");
    }
    if (statement.from() == null
        || statement.through() == null
        || statement.from().getYear() < 1
        || statement.through().getYear() > 9999) {
      throw new IllegalArgumentException("Statement must declare a valid inclusive period");
    }
    return account;
  }

  private ImportPlan planImport(long accountId, MBankStatementParser.Statement statement) {
    var from = statement.from();
    var through = statement.through();
    var nearby =
        jdbc.query(
            """
            SELECT id, source_sha256, period_start, period_end, opening_balance, closing_balance,
                   verified_coverage, transaction_count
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
                    rs.getBigDecimal("closing_balance"),
                    rs.getBoolean("verified_coverage"),
                    rs.getInt("transaction_count")),
            accountId,
            statement.checksum(),
            through.plusDays(1),
            from.minusDays(1));
    for (var stored : nearby) {
      if (stored.checksum().equals(statement.checksum())) {
        if (!stored.from().equals(from) || !stored.through().equals(through)) {
          throw new IllegalArgumentException("This file was already imported with another period");
        }
        return new ImportPlan(stored.id(), List.of(), Map.of());
      }
    }
    var overlapping =
        nearby.stream()
            .filter(stored -> !stored.from().isAfter(through) && !stored.through().isBefore(from))
            .toList();
    var duplicates =
        overlapping.isEmpty()
            ? Map.<Integer, BookingReference>of()
            : verifyOverlaps(accountId, statement, overlapping);
    for (var stored : nearby) {
      if ((stored.through().isBefore(from)
              && stored.closing().compareTo(statement.openingBalance()) != 0)
          || (stored.from().isAfter(through)
              && stored.opening().compareTo(statement.closingBalance()) != 0)) {
        throw new IllegalArgumentException("Adjacent statement balances do not reconcile");
      }
    }
    return new ImportPlan(
        null,
        IntStream.range(0, statement.transactions().size())
            .filter(index -> !duplicates.containsKey(index))
            .boxed()
            .toList(),
        duplicates);
  }

  private Map<Integer, BookingReference> verifyOverlaps(
      long accountId, MBankStatementParser.Statement statement, List<StoredStatement> overlapping) {
    if (overlapping.stream().anyMatch(stored -> !stored.verified())) {
      throw new IllegalArgumentException("Statement overlaps an unverified import");
    }
    var first =
        overlapping.stream().map(StoredStatement::from).min(LocalDate::compareTo).orElseThrow();
    var canonical =
        jdbc.query(
            """
            SELECT t.statement_id, t.source_ordinal,
                   t.booking_date, t.operation_date, t.description, t.title, t.counterparty_name,
                   t.counterparty_account, t.counterparty_account_raw, t.signed_amount, t.balance_after
            FROM investory.bank_ledger_transaction t
            JOIN investory.bank_ledger_statement s ON t.statement_id = s.id
            WHERE s.account_id = ? AND t.booking_date BETWEEN ? AND ?
            ORDER BY t.booking_date, t.statement_id, t.source_ordinal
            """,
            (rs, index) ->
                new CanonicalBooking(
                    new BookingReference(rs.getLong("statement_id"), rs.getInt("source_ordinal")),
                    new MBankStatementParser.Transaction(
                        rs.getObject("booking_date", LocalDate.class),
                        rs.getObject("operation_date", LocalDate.class),
                        rs.getString("description"),
                        rs.getString("title"),
                        rs.getString("counterparty_name"),
                        rs.getString("counterparty_account"),
                        rs.getString("counterparty_account_raw"),
                        rs.getBigDecimal("signed_amount"),
                        rs.getBigDecimal("balance_after"))),
            accountId,
            first,
            statement.through());
    var booked = canonical.stream().map(CanonicalBooking::transaction).toList();
    var incoming = statement.transactions();
    for (var stored : overlapping) {
      var from = stored.from().isAfter(statement.from()) ? stored.from() : statement.from();
      var through =
          stored.through().isBefore(statement.through()) ? stored.through() : statement.through();
      var storedOpening = balanceBefore(stored.opening(), booked, stored.from(), from);
      var incomingOpening =
          balanceBefore(statement.openingBalance(), incoming, statement.from(), from);
      if (storedOpening.compareTo(incomingOpening) != 0
          || !bookingsBetween(booked, from, through)
              .equals(bookingsBetween(incoming, from, through))) {
        throw new IllegalArgumentException(
            "Overlapping statement bookings or balances do not match");
      }
    }
    var references =
        canonical.stream()
            .collect(Collectors.groupingBy(booking -> bookingEvidence(booking.transaction())));
    var incomingByDay =
        IntStream.range(0, incoming.size())
            .filter(
                index ->
                    overlapping.stream()
                        .anyMatch(
                            stored ->
                                inRange(
                                    incoming.get(index).bookingDate(),
                                    stored.from(),
                                    stored.through())))
            .boxed()
            .collect(Collectors.groupingBy(index -> incoming.get(index).bookingDate()));
    var duplicates = new HashMap<Integer, BookingReference>();
    var repeatedDays =
        incomingByDay.entrySet().stream()
            .filter(
                day ->
                    day.getValue().stream()
                        .anyMatch(
                            index ->
                                references.get(bookingEvidence(incoming.get(index))).size() > 1))
            .map(Map.Entry::getKey)
            .collect(Collectors.toSet());
    for (var day : incomingByDay.entrySet()) {
      if (!repeatedDays.contains(day.getKey())) {
        for (int index : day.getValue()) {
          duplicates.put(
              index, references.get(bookingEvidence(incoming.get(index))).getFirst().reference());
        }
      }
    }
    if (!repeatedDays.isEmpty()) {
      var incomingForward =
          requireForward(
              incoming.stream().map(MBankStatementParser.BalanceStep::from).toList(),
              statement.openingBalance());
      var canonicalByDay =
          canonical.stream()
              .filter(row -> repeatedDays.contains(row.transaction().bookingDate()))
              .collect(Collectors.groupingBy(row -> row.transaction().bookingDate()));
      var storedDirections = new HashMap<Long, Boolean>();
      for (var day : repeatedDays) {
        var dayRows = canonicalByDay.get(day);
        var source = dayRows.getFirst().reference().statementId();
        if (dayRows.stream().anyMatch(row -> row.reference().statementId() != source)) {
          throw ambiguousOccurrences();
        }
        var forward =
            storedDirections.computeIfAbsent(
                source,
                id -> {
                  var stored =
                      overlapping.stream()
                          .filter(candidate -> candidate.id() == id)
                          .findFirst()
                          .orElseThrow(BankStatementLedger::ambiguousOccurrences);
                  return requireForward(sourceBalances(stored), stored.opening());
                });
        var ordered =
            dayRows.stream()
                .sorted(Comparator.comparingInt(row -> row.reference().ordinal()))
                .toList();
        if (!forward) ordered = ordered.reversed();
        var indices = incomingByDay.get(day);
        if (!incomingForward) indices = indices.reversed();
        for (int i = 0; i < indices.size(); i++) {
          int index = indices.get(i);
          var booking = ordered.get(i);
          if (!bookingEvidence(booking.transaction())
              .equals(bookingEvidence(incoming.get(index)))) {
            throw ambiguousOccurrences();
          }
          duplicates.put(index, booking.reference());
        }
      }
    }
    return Map.copyOf(duplicates);
  }

  private List<MBankStatementParser.BalanceStep> sourceBalances(StoredStatement source) {
    // Recover full source order, including rows that were deduplicated on that import.
    var balances =
        jdbc.query(
            """
        SELECT source_ordinal, signed_amount, balance_after FROM investory.bank_ledger_transaction
        WHERE statement_id = ?
        UNION ALL
        SELECT d.source_ordinal, t.signed_amount, t.balance_after
        FROM investory.bank_ledger_duplicate_booking d
        JOIN investory.bank_ledger_transaction t ON t.statement_id = d.canonical_statement_id
          AND t.source_ordinal = d.canonical_source_ordinal
        WHERE d.statement_id = ?
        ORDER BY source_ordinal
        """,
            (rs, index) -> {
              if (rs.getInt("source_ordinal") != index + 1) throw ambiguousOccurrences();
              return new MBankStatementParser.BalanceStep(
                  rs.getBigDecimal("signed_amount"), rs.getBigDecimal("balance_after"));
            },
            source.id(),
            source.id());
    if (balances.size() != source.transactionCount()) throw ambiguousOccurrences();
    return balances;
  }

  private static boolean requireForward(
      List<MBankStatementParser.BalanceStep> rows, BigDecimal opening) {
    boolean forward = MBankStatementParser.balancesMatch(rows, opening);
    if (forward == MBankStatementParser.balancesMatch(rows.reversed(), opening)) {
      throw ambiguousOccurrences();
    }
    return forward;
  }

  private static IllegalArgumentException ambiguousOccurrences() {
    return new IllegalArgumentException(
        "Overlapping repeated bookings have ambiguous running-balance order");
  }

  private static BigDecimal balanceBefore(
      BigDecimal opening,
      List<MBankStatementParser.Transaction> rows,
      LocalDate from,
      LocalDate day) {
    return rows.stream()
        .filter(row -> !row.bookingDate().isBefore(from) && row.bookingDate().isBefore(day))
        .map(MBankStatementParser.Transaction::amount)
        .reduce(opening, BigDecimal::add);
  }

  private static Map<MBankStatementParser.Transaction, Long> bookingsBetween(
      List<MBankStatementParser.Transaction> rows, LocalDate from, LocalDate through) {
    return rows.stream()
        .filter(row -> inRange(row.bookingDate(), from, through))
        .map(BankStatementLedger::bookingEvidence)
        .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
  }

  private static MBankStatementParser.Transaction bookingEvidence(
      MBankStatementParser.Transaction row) {
    return new MBankStatementParser.Transaction(
        row.bookingDate(),
        row.operationDate(),
        row.description(),
        row.title(),
        row.counterpartyName(),
        row.counterpartyAccount(),
        row.rawCounterpartyAccount(),
        row.amount().stripTrailingZeros(),
        row.balanceAfter().stripTrailingZeros());
  }

  private static boolean inRange(LocalDate date, LocalDate from, LocalDate through) {
    return !date.isBefore(from) && !date.isAfter(through);
  }

  private record ImportPlan(
      Long existingId, List<Integer> newOrdinals, Map<Integer, BookingReference> duplicates) {}

  private record BookingReference(long statementId, int ordinal) {}

  private record CanonicalBooking(
      BookingReference reference, MBankStatementParser.Transaction transaction) {}

  public record ImportPreview(
      long accountId,
      String accountName,
      String currency,
      LocalDate from,
      LocalDate through,
      int newBookings,
      int duplicateBookings,
      String revision) {}

  public record ImportAttempt(ImportResult result, ImportPreview updatedPreview) {}

  public record ImportResult(
      long statementId,
      boolean newlyImported,
      int bookingCount,
      int newBookings,
      LocalDate from,
      LocalDate through) {
    public int duplicateBookings() {
      return bookingCount - newBookings;
    }
  }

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
      BigDecimal closing,
      boolean verified,
      int transactionCount) {}
}
