package com.smartbox.investory.profile.application;

import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.ESTIMATED_ALLOCATION;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.REFUND;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.SPENDING;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.TAX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AnnualBankCashFlowsTest {
  @Test
  void keepsEstimatedAllocationsSeparateAndSuppressesThemWhenTheOwnedAccountHasEvidence() {
    var allocation = entry(1, "main", "secondary", "2026-01-02", "-100");
    var incoming = entry(2, "secondary", "main", "2026-01-02", "100");
    var purchase = entry(3, "secondary", null, "2026-01-04", "-70");
    var decisions =
        Map.of(
            allocation.id(), new Decision(ESTIMATED_ALLOCATION, null),
            purchase.id(), new Decision(SPENDING, null));

    var estimate =
        AnnualBankCashFlows.review(2026, List.of(allocation), decisions, Set.of("secondary"));
    var observed =
        AnnualBankCashFlows.review(
            2026, List.of(purchase, incoming, allocation), decisions, Set.of());
    var ambiguous =
        AnnualBankCashFlows.review(2026, List.of(allocation, purchase), decisions, Set.of());

    assertThat(estimate.totals().get("PLN").estimatedSpending()).isEqualByComparingTo("100");
    assertThat(estimate.totals().get("PLN").spending()).isZero();
    assertThat(observed.totals().get("PLN").estimatedSpending()).isZero();
    assertThat(observed.totals().get("PLN").spending()).isEqualByComparingTo("70");
    assertThat(observed.needsReview()).isEmpty();
    assertThat(ambiguous.needsReview()).containsExactly(allocation.id());
  }

  @Test
  void keepsSignedTaxPaymentsAndRefundsOutOfSpendingAndIncome() {
    var payment = entry(1, "main", null, "2026-01-02", "-120");
    var refund = entry(2, "main", null, "2026-02-02", "45");
    var report =
        AnnualBankCashFlows.review(
            2026,
            List.of(payment, refund),
            Map.of(payment.id(), new Decision(TAX, null), refund.id(), new Decision(TAX, null)));

    var totals = report.totals().get("PLN");
    assertThat(totals.cashChange()).isEqualByComparingTo("-75");
    assertThat(totals.tax()).isEqualByComparingTo("75");
    assertThat(totals.spending()).isZero();
    assertThat(totals.income()).isZero();
  }

  @Test
  void excludesUniquelyMatchedOwnedTransfersInBothBookingYears() {
    var outgoing = entry(1, "main", "secondary", "2025-12-31", "-45");
    var incoming = entry(2, "secondary", "main", "2026-01-02", "45");
    var entries = List.of(outgoing, incoming);

    var before = AnnualBankCashFlows.review(2025, entries, Map.of());
    var after = AnnualBankCashFlows.review(2026, entries.reversed(), Map.of());

    assertThat(before.totals().get("PLN").cashChange()).isEqualByComparingTo("-45");
    assertThat(after.totals().get("PLN").cashChange()).isEqualByComparingTo("45");
    assertThat(after.totals().get("PLN").income()).isZero();
    assertThat(before.totals().get("PLN").spending()).isZero();
    assertThat(before.needsReview()).isEmpty();
    assertThat(after.needsReview()).isEmpty();
  }

  @Test
  void doesNotGuessBetweenEqualTransferCandidates() {
    var outgoing = entry(1, "main", "secondary", "2026-01-01", "-45");
    var first = entry(2, "secondary", "main", "2026-01-02", "45");
    var second = entry(3, "secondary", "main", "2026-01-02", "45");

    var report = AnnualBankCashFlows.review(2026, List.of(second, outgoing, first), Map.of());

    assertThat(report.needsReview()).containsExactly(outgoing.id(), first.id(), second.id());
    assertThat(report.totals().get("PLN").income()).isZero();
  }

  @Test
  void appliesLinkedRefundInItsOwnBookingYearWithoutRewritingThePurchaseYear() {
    var purchase = entry(1, "main", null, "2025-12-31", "-50");
    var refund = entry(2, "main", null, "2026-01-02", "20");
    var overRefund = entry(3, "main", null, "2026-01-03", "40");
    var entries = List.of(overRefund, refund, purchase);
    var decisions =
        Map.of(
            purchase.id(), new Decision(SPENDING, null),
            refund.id(), new Decision(REFUND, purchase.id()),
            overRefund.id(), new Decision(REFUND, purchase.id()));

    var before = AnnualBankCashFlows.review(2025, entries, decisions);
    var after = AnnualBankCashFlows.review(2026, entries, decisions);

    assertThat(before.totals().get("PLN").spending()).isEqualByComparingTo("50");
    assertThat(after.totals().get("PLN").spending()).isEqualByComparingTo("-20");
    assertThat(after.totals().get("PLN").income()).isZero();
    assertThat(after.needsReview()).containsExactly(overRefund.id());
  }

  private static Entry entry(
      long statement, String account, String counterparty, String date, String amount) {
    return new Entry(
        new EntryId(statement, 1),
        account,
        counterparty,
        LocalDate.parse(date),
        "PLN",
        new BigDecimal(amount));
  }

  @Test
  void normalizesEachBookingAtItsOwnRateWithoutPublishingPartialTotals() {
    var january =
        new Entry(
            new EntryId(1, 1),
            "main",
            null,
            LocalDate.of(2026, 1, 2),
            "EUR",
            BigDecimal.TEN.negate());
    var february =
        new Entry(
            new EntryId(2, 1),
            "main",
            null,
            LocalDate.of(2026, 2, 2),
            "EUR",
            BigDecimal.TEN.negate());
    var unresolved = entry(3, "other", null, "2026-02-03", "15");
    var report =
        AnnualBankCashFlows.review(
            2026,
            List.of(january, february, unresolved),
            Map.of(
                january.id(),
                new Decision(SPENDING, null),
                february.id(),
                new Decision(SPENDING, null)));

    var total =
        report.normalizedTotals(
            row ->
                row.amount()
                    .multiply(
                        row.currency().equals("PLN")
                            ? BigDecimal.ONE
                            : BigDecimal.valueOf(row.bookingDate().getMonthValue() + 3)));

    assertThat(total.cashChange()).isEqualByComparingTo("-75");
    assertThat(total.spending()).isEqualByComparingTo("90");
    assertThat(total.income()).isZero();
    assertThatThrownBy(
            () ->
                report.normalizedTotals(
                    row -> {
                      if (row.equals(february))
                        throw new IllegalStateException("Missing booking rate");
                      return row.amount();
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Missing booking rate");
  }
}
