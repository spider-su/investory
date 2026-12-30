package com.smartbox.investory.app.bank;

import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.integrations.bank.BankStatementLedger.AccountRole;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Allocation;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EstimateCoverage;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.FundingPurpose;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

final class BankReviewEvidence {
  private BankReviewEvidence() {}

  static List<Integer> closedYears(long portfolioId, JdbcTemplate jdbc) {
    return jdbc.queryForList(
        """
        SELECT planning_year FROM investory.retirement_planning_years
        WHERE portfolio_id = ? AND status = 'CLOSED'
        """,
        Integer.class,
        portfolioId);
  }

  static Set<EntryId> normalizationExclusionIds(long portfolioId, JdbcTemplate jdbc) {
    return normalizationExclusionReasons(portfolioId, jdbc).keySet();
  }

  static Map<EntryId, String> normalizationExclusionReasons(long portfolioId, JdbcTemplate jdbc) {
    return jdbc.query(
        """
        SELECT e.statement_id, e.source_ordinal, e.reason
        FROM investory.bank_review_normalization_exclusion e
        JOIN investory.bank_ledger_transaction t USING (statement_id, source_ordinal)
        JOIN investory.bank_ledger_statement s ON s.id = t.statement_id
        JOIN investory.bank_ledger_account a ON a.id = s.account_id
        WHERE a.profile_id = ?
        ORDER BY t.booking_date, e.statement_id, e.source_ordinal
        """,
        rs -> {
          var exclusions = new LinkedHashMap<EntryId, String>();
          while (rs.next()) {
            exclusions.put(
                new EntryId(rs.getLong("statement_id"), rs.getInt("source_ordinal")),
                rs.getString("reason"));
          }
          return java.util.Collections.unmodifiableMap(exclusions);
        },
        portfolioId);
  }

  static BigDecimal convert(Entry entry, CurrencyType target, CurrencyConversion fx) {
    CurrencyType source;
    try {
      source = CurrencyType.valueOf(entry.currency());
    } catch (IllegalArgumentException e) {
      throw new CurrencyConversionUnavailableException(
          "Unsupported bank currency: " + entry.currency());
    }

    return fx.convertToBaseCurrency(entry.amount(), target, source, entry.bookingDate());
  }

  static Map<EntryId, BigDecimal> convertPortions(
      Entry booking, Map<EntryId, BigDecimal> portions, Function<Entry, BigDecimal> convert) {
    var converted = new HashMap<EntryId, BigDecimal>();
    BigDecimal cumulative = BigDecimal.ZERO;
    BigDecimal previous = BigDecimal.ZERO;
    // Convert cumulative amounts so rounded portions sum to the converted booking.
    for (var portion : portions.entrySet()) {
      cumulative = cumulative.add(portion.getValue());
      var value = convert.apply(booking.withAmount(cumulative));
      converted.put(portion.getKey(), value.subtract(previous));
      previous = value;
    }
    return converted;
  }

  static Map<EntryId, Decision> decisions(long profileId, JdbcTemplate jdbc) {
    return jdbc.query(
        """
        SELECT d.*, x.original_statement_id, x.original_source_ordinal, x.amount
        FROM investory.bank_review_decision d
        JOIN investory.bank_ledger_statement s ON s.id = d.statement_id
        JOIN investory.bank_ledger_account a ON a.id = s.account_id
        LEFT JOIN investory.bank_review_adjustment_allocation x USING (statement_id, source_ordinal)
        WHERE a.profile_id = ?
        ORDER BY x.original_statement_id, x.original_source_ordinal
        """,
        rs -> {
          var decisions = new HashMap<EntryId, Decision>();
          var split = new HashMap<EntryId, List<Allocation>>();
          while (rs.next()) {
            var id = new EntryId(rs.getLong("statement_id"), rs.getInt("source_ordinal"));
            var target = rs.getObject("related_statement_id", Long.class);
            var purpose = rs.getString("funding_purpose");
            var splitRent = rs.getBigDecimal("split_rent_amount");
            var rentalMonth = rs.getObject("split_rental_month", LocalDate.class);
            decisions.put(
                id,
                new Decision(
                    Kind.valueOf(rs.getString("kind")),
                    target == null
                        ? null
                        : new EntryId(target, rs.getInt("related_source_ordinal")),
                    List.of(),
                    rs.getObject("rental_asset_id", Long.class),
                    purpose == null ? null : FundingPurpose.valueOf(purpose),
                    rs.getObject("spending_rule_id", Long.class),
                    rs.getObject("estimate_coverage_account_id", Long.class),
                    splitRent == null
                        ? null
                        : new AnnualBankCashFlows.RentalSplit(
                            splitRent,
                            rs.getBigDecimal("split_reimbursement_amount"),
                            rs.getObject("split_reimbursement_asset_id", Long.class),
                            rentalMonth == null ? null : YearMonth.from(rentalMonth))));
            var original = rs.getObject("original_statement_id", Long.class);
            if (original != null) {
              split
                  .computeIfAbsent(id, key -> new ArrayList<>())
                  .add(
                      new Allocation(
                          new EntryId(original, rs.getInt("original_source_ordinal")),
                          rs.getBigDecimal("amount")));
            }
          }
          split.forEach(
              (id, allocations) ->
                  decisions.computeIfPresent(
                      id, (key, decision) -> new Decision(decision.kind(), null, allocations)));
          return decisions;
        },
        profileId);
  }

  static boolean owned(BankStatementLedger.Account account) {
    return account.role() != AccountRole.EXTERNAL && account.role() != AccountRole.FAMILY;
  }

  static boolean householdEstimateDestination(BankStatementLedger.Account account) {
    return account.role() == AccountRole.EVERYDAY_SPENDING;
  }

  static boolean rentalAvailable(JdbcTemplate jdbc, long portfolioId, long assetId) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM investory.real_estate WHERE portfolio_id = ? AND id = ?)",
            Boolean.class,
            portfolioId,
            assetId));
  }

  static List<RentalOption> rentalOptions(JdbcTemplate jdbc, long portfolioId) {
    return jdbc.query(
        "SELECT id, name FROM investory.real_estate WHERE portfolio_id = ? ORDER BY name, id",
        (rs, row) -> new RentalOption(rs.getLong("id"), rs.getString("name")),
        portfolioId);
  }

  record RentalOption(long id, String name) {}

  static void saveDecision(JdbcTemplate jdbc, EntryId id, Decision decision) {
    var anchor = decision.originals().findFirst().orElse(null);
    var split = decision.rentalSplit();
    jdbc.update(
        """
        INSERT INTO investory.bank_review_decision
            (statement_id, source_ordinal, kind, related_statement_id, related_source_ordinal,
             rental_asset_id, funding_purpose, estimate_coverage_account_id, split_rent_amount,
             split_reimbursement_amount, split_reimbursement_asset_id, split_rental_month)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (statement_id, source_ordinal) DO UPDATE SET kind = excluded.kind,
            related_statement_id = excluded.related_statement_id,
            related_source_ordinal = excluded.related_source_ordinal,
            rental_asset_id = excluded.rental_asset_id, funding_purpose = excluded.funding_purpose,
            spending_rule_id = NULL, estimate_coverage_account_id = excluded.estimate_coverage_account_id,
            split_rent_amount = excluded.split_rent_amount,
            split_reimbursement_amount = excluded.split_reimbursement_amount,
            split_reimbursement_asset_id = excluded.split_reimbursement_asset_id,
            split_rental_month = excluded.split_rental_month
        """,
        id.statementId(),
        id.sourceOrdinal(),
        decision.kind().name(),
        anchor == null ? null : anchor.statementId(),
        anchor == null ? null : anchor.sourceOrdinal(),
        decision.rentalAssetId(),
        decision.fundingPurpose() == null ? null : decision.fundingPurpose().name(),
        decision.estimateCoverageAccountId(),
        split == null ? null : split.rentAmount(),
        split == null ? null : split.reimbursementAmount(),
        split == null ? null : split.reimbursementAssetId(),
        split == null || split.rentalPeriod() == null ? null : split.rentalPeriod().atDay(1));
    jdbc.update(
        """
        DELETE FROM investory.bank_review_adjustment_allocation
        WHERE statement_id = ? AND source_ordinal = ?
        """,
        id.statementId(),
        id.sourceOrdinal());
    for (var allocation : decision.allocations()) {
      jdbc.update(
          """
          INSERT INTO investory.bank_review_adjustment_allocation
              (statement_id, source_ordinal, original_statement_id, original_source_ordinal, amount)
          VALUES (?, ?, ?, ?, ?)
          """,
          id.statementId(),
          id.sourceOrdinal(),
          allocation.original().statementId(),
          allocation.original().sourceOrdinal(),
          allocation.amount());
    }
  }

  static Map<Long, Integer> expectedCoverage(
      List<BankStatementLedger.Account> accounts, Map<Long, Integer> coverage) {
    return accounts.stream()
        .filter(BankStatementLedger.Account::expectsStatements)
        .collect(
            Collectors.toMap(
                BankStatementLedger.Account::id,
                account -> coverage.getOrDefault(account.id(), 0)));
  }

  static boolean missingCardCounterparty(BankStatementLedger.LedgerTransaction row) {
    return missingCardAccount(row.transaction().counterpartyAccount())
        && missingCardAccount(row.rawCounterpartyAccount());
  }

  private static boolean missingCardAccount(String account) {
    return account == null || "''".equals(account);
  }

  static AnnualBankCashFlows.Report report(
      int year,
      List<BankStatementLedger.LedgerTransaction> rows,
      Map<EntryId, Decision> decisions,
      List<BankStatementLedger.Account> accounts,
      Map<Long, Integer> coverage) {
    var bookedAccounts =
        rows.stream()
            .filter(row -> row.transaction().bookingDate().getYear() == year)
            .map(BankStatementLedger.LedgerTransaction::accountId)
            .collect(Collectors.toSet());
    return AnnualBankCashFlows.review(
        year,
        rows.stream()
            .map(
                row -> {
                  var transaction = row.transaction();
                  var id = new EntryId(row.statementId(), row.sourceOrdinal());
                  var decision = decisions.get(id);
                  return new Entry(
                      id,
                      transaction.externalAccountId(),
                      decision != null
                              && decision.estimateCoverageAccountId() != null
                              && missingCardCounterparty(row)
                          ? null
                          : transaction.counterpartyAccount(),
                      transaction.bookingDate(),
                      transaction.currency(),
                      transaction.amount());
                })
            .toList(),
        decisions,
        accounts.stream()
            .filter(
                account -> owned(account) && Integer.valueOf(0).equals(coverage.get(account.id())))
            .map(BankStatementLedger.Account::externalAccountId)
            .collect(Collectors.toUnmodifiableSet()),
        accounts.stream()
            .filter(account -> !owned(account))
            .map(BankStatementLedger.Account::externalAccountId)
            .collect(Collectors.toUnmodifiableSet()),
        accounts.stream()
            .filter(account -> account.role() == AccountRole.INVESTMENT)
            .map(BankStatementLedger.Account::externalAccountId)
            .collect(Collectors.toUnmodifiableSet()),
        accounts.stream()
            .filter(BankReviewEvidence::householdEstimateDestination)
            .filter(
                account ->
                    coverage.containsKey(account.id()) || bookedAccounts.contains(account.id()))
            .collect(
                Collectors.toUnmodifiableMap(
                    BankStatementLedger.Account::id,
                    account ->
                        coverage.getOrDefault(account.id(), 0) > 0
                                || bookedAccounts.contains(account.id())
                            ? EstimateCoverage.COVERED
                            : EstimateCoverage.UNCOVERED)));
  }
}
