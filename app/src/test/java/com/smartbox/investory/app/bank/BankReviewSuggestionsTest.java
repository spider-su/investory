package com.smartbox.investory.app.bank;

import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.REFUND;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.REVERSAL;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.SPENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.smartbox.investory.integrations.bank.BankStatementLedger.LedgerTransaction;
import com.smartbox.investory.integrations.bank.ExternalBankTransaction;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class BankReviewSuggestionsTest {
  private static final String OWNER = "11111111111111111111111111";
  private static final String OTHER_OWNER = "22222222222222222222222222";
  private static final String MERCHANT = "33333333333333333333333333";

  @Test
  void suggestsExactReversalWithoutChoosingAnAdjustmentType() {
    var debit = row(1, 1, OWNER, MERCHANT, "-100", "PLN");
    var credit = row(2, 2, OWNER, "PL " + MERCHANT, "100.00", "PLN");

    assertThat(suggest(List.of(credit, debit), spending(debit), Set.of(OWNER)).get(id(credit)))
        .extracting(
            BankReviewSuggestions.Suggestion::kind, BankReviewSuggestions.Suggestion::related)
        .containsExactly(tuple(null, id(debit)), tuple(REVERSAL, id(debit)));
  }

  @Test
  void appliesRemainingCapacityAndDoesNotSuggestPartialReversal() {
    var debit = row(1, 1, OWNER, MERCHANT, "-100", "PLN");
    var refunded = row(2, 2, OWNER, MERCHANT, "40", "PLN");
    var credit = row(3, 3, OWNER, MERCHANT, "60", "PLN");
    var excess = row(4, 4, OWNER, MERCHANT, "60.01", "PLN");
    var decisions =
        Map.of(
            id(debit), new Decision(SPENDING, null), id(refunded), new Decision(REFUND, id(debit)));

    var result = suggest(List.of(excess, refunded, credit, debit), decisions, Set.of(OWNER));

    assertThat(result).containsOnlyKeys(id(credit));
    assertThat(result.get(id(credit)))
        .extracting(
            BankReviewSuggestions.Suggestion::kind, BankReviewSuggestions.Suggestion::related)
        .containsExactly(tuple(null, id(debit)));
  }

  @Test
  void rejectsAmbiguousOriginalsAndUnverifiedIdentityCurrencyDateOrDecision() {
    var debit = row(1, 1, OWNER, MERCHANT, "-100", "PLN");
    var credit = row(2, 2, OWNER, MERCHANT, "100", "PLN");
    var duplicate = row(3, 1, OWNER, MERCHANT, "-100", "PLN");
    var sameDay = row(4, 2, OWNER, MERCHANT, "-100", "PLN");
    var differentCurrency = row(5, 2, OWNER, MERCHANT, "100", "EUR");
    var nameDebit = row(6, 1, OWNER, "Merchant Name", "-100", "PLN");
    var nameCredit = row(7, 2, OWNER, "Merchant Name", "100", "PLN");

    assertThat(
            suggest(List.of(debit, credit, duplicate), spending(debit, duplicate), Set.of(OWNER)))
        .isEmpty();
    assertThat(suggest(List.of(credit, sameDay, debit), spending(sameDay), Set.of(OWNER)))
        .isEmpty();
    assertThat(
            suggest(
                List.of(debit, differentCurrency, nameDebit, nameCredit),
                spending(debit, nameDebit),
                Set.of(OWNER)))
        .isEmpty();
  }

  @Test
  void hintsInBothDirectionsForExactOwnedIdentifiersButNeverForNames() {
    var debit = row(1, 1, OWNER, OTHER_OWNER, "-100", "PLN");
    var credit = row(2, 2, OTHER_OWNER, OWNER, "50", "PLN");
    var namesake = row(3, 2, OWNER, "Same Name", "-100", "PLN");

    var result = suggest(List.of(namesake, credit, debit), Map.of(), Set.of(OWNER, OTHER_OWNER));

    assertThat(result).containsOnlyKeys(id(debit), id(credit));
    assertThat(result.values())
        .allSatisfy(
            suggestions ->
                assertThat(suggestions)
                    .extracting(
                        BankReviewSuggestions.Suggestion::kind,
                        BankReviewSuggestions.Suggestion::related)
                    .containsExactly(tuple(null, null)));
  }

  @Test
  void findsReciprocalBookingsUsingCanonicalAccountsAndEqualOppositeAmounts() {
    var debit = row(1, 1, OWNER, "PL " + OTHER_OWNER, "-100", "PLN");
    var credit = row(2, 2, OTHER_OWNER, OWNER, "100.00", "PLN");

    var result = suggest(List.of(credit, debit), Map.of(), Set.of());

    assertThat(result).containsOnlyKeys(id(debit), id(credit));
    assertThat(result.get(id(debit)))
        .extracting(
            BankReviewSuggestions.Suggestion::kind, BankReviewSuggestions.Suggestion::related)
        .containsExactly(tuple(null, id(credit)));
    assertThat(result.get(id(credit)))
        .extracting(
            BankReviewSuggestions.Suggestion::kind, BankReviewSuggestions.Suggestion::related)
        .containsExactly(tuple(null, id(debit)));
  }

  @Test
  void doesNotPickBetweenReciprocalCandidates() {
    var debit = row(1, 1, OWNER, OTHER_OWNER, "-100", "PLN");
    var credit = row(2, 2, OTHER_OWNER, OWNER, "100", "PLN");
    var duplicate = row(3, 2, OTHER_OWNER, OWNER, "100", "PLN");

    assertThat(suggest(List.of(duplicate, debit, credit), Map.of(), Set.of())).isEmpty();
  }

  private static Map<EntryId, List<BankReviewSuggestions.Suggestion>> suggest(
      List<LedgerTransaction> source, Map<EntryId, Decision> decisions, Set<String> ownedAccounts) {
    var entries =
        source.stream()
            .map(
                row -> {
                  var tx = row.transaction();
                  return new Entry(
                      id(row),
                      tx.externalAccountId(),
                      tx.counterpartyAccount(),
                      tx.bookingDate(),
                      tx.currency(),
                      tx.amount());
                })
            .toList();
    return BankReviewSuggestions.suggest(
        AnnualBankCashFlows.review(2025, entries, decisions), source, decisions, ownedAccounts);
  }

  private static Map<EntryId, Decision> spending(LedgerTransaction... rows) {
    return Arrays.stream(rows)
        .collect(
            Collectors.toMap(BankReviewSuggestionsTest::id, row -> new Decision(SPENDING, null)));
  }

  private static EntryId id(LedgerTransaction row) {
    return new EntryId(row.statementId(), row.sourceOrdinal());
  }

  private static LedgerTransaction row(
      int ordinal, int day, String account, String counterparty, String amount, String currency) {
    var transaction =
        new ExternalBankTransaction(
            null,
            account,
            null,
            LocalDate.of(2025, 1, day),
            null,
            null,
            new BigDecimal(amount),
            currency,
            "Same Name",
            counterparty,
            null,
            null,
            null);
    return new LedgerTransaction(1, ordinal, 1, transaction, null, counterparty, null);
  }
}
