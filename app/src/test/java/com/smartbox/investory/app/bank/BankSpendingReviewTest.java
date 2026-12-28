package com.smartbox.investory.app.bank;

import static com.smartbox.investory.app.bank.BankSpendingReview.Treatment.ANNUAL_EXTRA;
import static com.smartbox.investory.app.bank.BankSpendingReview.Treatment.RECURRING;
import static org.assertj.core.api.Assertions.assertThat;

import com.smartbox.investory.app.bank.BankSpendingReview.Assignment;
import com.smartbox.investory.app.bank.BankSpendingReview.Rule;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BankSpendingReviewTest {
  @Test
  void comparesNetRecurringAndAnnualExtrasWithoutCountingTransfersOrOtherCurrencies() {
    var utilities = entry(1, "PLN", "-100");
    var dental = entry(2, "PLN", "-500");
    var refund = entry(3, "PLN", "20");
    var unmapped = entry(4, "PLN", "-30");
    var foreign = entry(5, "USD", "-10");
    var exceptional = entry(6, "PLN", "-80");
    var decisions =
        Map.of(
            utilities.id(), new Decision(Kind.SPENDING, null),
            dental.id(), new Decision(Kind.SPENDING, null),
            refund.id(), new Decision(Kind.REFUND, utilities.id()),
            unmapped.id(), new Decision(Kind.SPENDING, null),
            foreign.id(), new Decision(Kind.SPENDING, null),
            exceptional.id(), new Decision(Kind.EXCEPTIONAL, null));
    var report =
        AnnualBankCashFlows.review(
            2030, List.of(utilities, dental, refund, unmapped, foreign, exceptional), decisions);

    var totals =
        BankSpendingReview.actuals(
            report,
            decisions,
            Map.of(
                utilities.id(), new Assignment(10L, RECURRING, null),
                dental.id(), new Assignment(11L, ANNUAL_EXTRA, null),
                exceptional.id(), new Assignment(10L, RECURRING, null)),
            "PLN");
    assertThat(totals.recurring()).containsExactlyEntriesOf(Map.of(10L, new BigDecimal("80")));
    assertThat(totals.extras()).containsExactlyEntriesOf(Map.of(11L, new BigDecimal("500")));
    assertThat(totals.unmappedCount()).isEqualTo(1);
    assertThat(totals.unmappedAmount()).isEqualByComparingTo("30");
    assertThat(totals.otherCurrencyCount()).isEqualTo(1);
  }

  @Test
  void onlyAnUnambiguousEligibleOutflowMatchesAndExtrasRequireTheirCurrencyAndThreshold() {
    var account = "0".repeat(26);
    var exact =
        new Rule(1, 10, account, "synthetic fee", ANNUAL_EXTRA, new BigDecimal("100"), "PLN");
    var broad = new Rule(2, 11, null, "synthetic fee", null, null, null);
    assertThat(
            BankSpendingReview.match(
                List.of(exact),
                Set.of(),
                account,
                " SYNTHETIC \u00a0 fee ",
                new BigDecimal("-200"),
                "PLN"))
        .isEqualTo(exact);
    assertThat(
            BankSpendingReview.match(
                List.of(exact, broad),
                Set.of(),
                account,
                "synthetic fee",
                new BigDecimal("-200"),
                "PLN"))
        .isNull();
    assertThat(
            BankSpendingReview.match(
                List.of(exact, broad),
                Set.of(),
                account,
                "synthetic fee",
                new BigDecimal("-20"),
                "PLN"))
        .isEqualTo(broad);
    assertThat(
            BankSpendingReview.match(
                List.of(exact), Set.of(), account, "synthetic fee", new BigDecimal("-200"), "USD"))
        .isNull();
    assertThat(
            BankSpendingReview.match(
                List.of(broad),
                Set.of(account),
                account,
                "synthetic fee",
                new BigDecimal("-200"),
                "PLN"))
        .isNull();
    assertThat(
            BankSpendingReview.match(
                List.of(broad), Set.of(), account, "synthetic fee", new BigDecimal("200"), "PLN"))
        .isNull();
  }

  private static Entry entry(int ordinal, String currency, String amount) {
    return new Entry(
        new EntryId(1, ordinal),
        "synthetic",
        null,
        LocalDate.of(2030, 1, ordinal),
        currency,
        new BigDecimal(amount));
  }
}
