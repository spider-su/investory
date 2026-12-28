package com.smartbox.investory.app.bank;

import com.smartbox.investory.integrations.bank.BankStatementLedger.LedgerTransaction;
import com.smartbox.investory.integrations.bank.MBankStatementParser;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Report;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class BankReviewSuggestions {
  private static final Pattern BANK_ACCOUNT =
      Pattern.compile("[0-9]{26}|(?!PL)[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}");

  private BankReviewSuggestions() {}

  /** Returns preview hints only. A null kind leaves the classification entirely to the owner. */
  static Map<EntryId, List<Suggestion>> suggest(
      Report report,
      List<LedgerTransaction> source,
      Map<EntryId, Decision> decisions,
      Set<String> ownedAccounts) {
    var rows = source.stream().map(Row::of).toList();
    var byId = rows.stream().collect(Collectors.toMap(Row::id, Function.identity()));
    var owned =
        ownedAccounts.stream().map(BankReviewSuggestions::identifier).collect(Collectors.toSet());
    var adjustments = adjustments(rows, byId, decisions);
    var spending =
        rows.stream()
            .filter(row -> row.amount().signum() < 0 && hasKind(row, decisions, Kind.SPENDING))
            .filter(
                row ->
                    row.counterparty() != null
                        && BANK_ACCOUNT.matcher(row.counterparty()).matches())
            .collect(Collectors.groupingBy(Row::counterpartyKey));
    var transfers =
        rows.stream()
            .filter(Row::hasTransferEndpoints)
            .filter(row -> !decisions.containsKey(row.id()))
            .collect(Collectors.groupingBy(row -> row.transferKey(false)));

    var result = new LinkedHashMap<EntryId, List<Suggestion>>();
    for (var id : report.needsReview()) {
      var row = byId.get(id);
      if (row == null || decisions.containsKey(id)) {
        continue;
      }
      var matches = reciprocalMatches(row, transfers);
      if (matches.size() == 1 && reciprocalMatches(matches.getFirst(), transfers).size() == 1) {
        result.put(
            id,
            List.of(
                new Suggestion(
                    "Possible transfer: reciprocal booking", null, matches.getFirst().id())));
      } else if (row.hasTransferEndpoints() && owned.contains(row.counterparty())) {
        result.put(
            id,
            List.of(new Suggestion("Review transfer involving a registered account", null, null)));
      } else if (matches.isEmpty()) {
        var suggested = possibleAdjustment(row, spending, adjustments);
        if (!suggested.isEmpty()) {
          result.put(id, suggested);
        }
      }
    }
    return Collections.unmodifiableMap(result);
  }

  private static List<Suggestion> possibleAdjustment(
      Row credit, Map<CounterpartyKey, List<Row>> spending, Map<EntryId, BigDecimal> adjustments) {
    if (credit.amount().signum() <= 0 || credit.counterparty() == null) {
      return List.of();
    }
    var candidates =
        spending.getOrDefault(credit.counterpartyKey(), List.of()).stream()
            .filter(original -> original.date().isBefore(credit.date()))
            .filter(
                original ->
                    original
                            .amount()
                            .negate()
                            .subtract(adjustments.getOrDefault(original.id(), BigDecimal.ZERO))
                            .compareTo(credit.amount())
                        >= 0)
            .limit(2)
            .toList();
    if (candidates.size() != 1) {
      return List.of();
    }
    var original = candidates.getFirst();
    var adjustment = new Suggestion("Possible spending adjustment", null, original.id());
    return original.amount().negate().compareTo(credit.amount()) == 0
        ? List.of(
            adjustment, new Suggestion("Possible full reversal", Kind.REVERSAL, original.id()))
        : List.of(adjustment);
  }

  private static Map<EntryId, BigDecimal> adjustments(
      List<Row> rows, Map<EntryId, Row> byId, Map<EntryId, Decision> decisions) {
    var totals = new HashMap<EntryId, BigDecimal>();
    for (var row : rows) {
      var decision = decisions.get(row.id());
      if (row.amount().signum() <= 0 || decision == null) {
        continue;
      }
      switch (decision.kind()) {
        case REFUND, REIMBURSEMENT, REVERSAL -> {
          var allocations =
              decision.allocations().isEmpty()
                  ? decision
                      .originals()
                      .map(
                          original ->
                              new com.smartbox.investory.profile.application.AnnualBankCashFlows
                                  .Allocation(original, row.amount()))
                      .toList()
                  : decision.allocations();
          for (var allocation : allocations) {
            var original = byId.get(allocation.original());
            if (original != null
                && row.currency().equals(original.currency())
                && !row.date().isBefore(original.date())) {
              totals.merge(original.id(), allocation.amount(), BigDecimal::add);
            }
          }
        }
        default -> {}
      }
    }
    return totals;
  }

  private static boolean hasKind(Row row, Map<EntryId, Decision> decisions, Kind kind) {
    var decision = decisions.get(row.id());
    return decision != null && decision.kind() == kind;
  }

  private static List<Row> reciprocalMatches(Row row, Map<TransferKey, List<Row>> transfers) {
    if (!row.hasTransferEndpoints()) {
      return List.of();
    }
    return transfers.getOrDefault(row.transferKey(true), List.of()).stream()
        .filter(other -> Math.abs(ChronoUnit.DAYS.between(row.date(), other.date())) <= 3)
        .limit(2)
        .toList();
  }

  private static String identifier(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    var canonical = MBankStatementParser.counterpartyAccount(value);
    return BANK_ACCOUNT.matcher(canonical).matches() ? canonical : value;
  }

  record Suggestion(String label, Kind kind, EntryId related) {}

  private record CounterpartyKey(String counterparty, String currency) {}

  private record TransferKey(
      String account, String counterparty, String currency, BigDecimal amount) {}

  private record Row(
      EntryId id,
      String account,
      String counterparty,
      LocalDate date,
      String currency,
      BigDecimal amount) {
    static Row of(LedgerTransaction row) {
      var tx = row.transaction();
      return new Row(
          new EntryId(row.statementId(), row.sourceOrdinal()),
          identifier(tx.externalAccountId()),
          identifier(tx.counterpartyAccount()),
          tx.bookingDate(),
          tx.currency(),
          tx.amount());
    }

    CounterpartyKey counterpartyKey() {
      return new CounterpartyKey(counterparty, currency);
    }

    boolean hasTransferEndpoints() {
      return account != null
          && counterparty != null
          && !account.equals(counterparty)
          && amount.signum() != 0;
    }

    TransferKey transferKey(boolean opposite) {
      return opposite
          ? new TransferKey(counterparty, account, currency, amount.negate().stripTrailingZeros())
          : new TransferKey(account, counterparty, currency, amount.stripTrailingZeros());
    }
  }
}
