package com.smartbox.investory.app.bank;

import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.integrations.bank.BankStatementLedger.AccountRole;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

final class BankReviewEvidence {
  private BankReviewEvidence() {}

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

  static Map<EntryId, Decision> decisions(long profileId, JdbcTemplate jdbc) {
    return jdbc.query(
        """
        SELECT d.* FROM investory.bank_review_decision d
        JOIN investory.bank_ledger_statement s ON s.id = d.statement_id
        JOIN investory.bank_ledger_account a ON a.id = s.account_id
        WHERE a.profile_id = ?
        """,
        rs -> {
          var decisions = new HashMap<EntryId, Decision>();
          while (rs.next()) {
            var target = rs.getObject("related_statement_id", Long.class);
            decisions.put(
                new EntryId(rs.getLong("statement_id"), rs.getInt("source_ordinal")),
                new Decision(
                    Kind.valueOf(rs.getString("kind")),
                    target == null
                        ? null
                        : new EntryId(target, rs.getInt("related_source_ordinal"))));
          }
          return decisions;
        },
        profileId);
  }

  static boolean owned(BankStatementLedger.Account account) {
    return account.role() != AccountRole.EXTERNAL && account.role() != AccountRole.FAMILY;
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

  static AnnualBankCashFlows.Report report(
      int year,
      List<BankStatementLedger.LedgerTransaction> rows,
      Map<EntryId, Decision> decisions,
      List<BankStatementLedger.Account> accounts,
      Map<Long, Integer> coverage) {
    return AnnualBankCashFlows.review(
        year,
        rows.stream()
            .map(
                row -> {
                  var transaction = row.transaction();
                  return new Entry(
                      new EntryId(row.statementId(), row.sourceOrdinal()),
                      transaction.externalAccountId(),
                      transaction.counterpartyAccount(),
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
            .collect(Collectors.toUnmodifiableSet()));
  }
}
