package com.smartbox.investory.app.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.smartbox.investory.app.bank.BankBaselineManifest.Booking;
import com.smartbox.investory.app.bank.BankBaselineManifest.Compensation;
import com.smartbox.investory.app.bank.BankBaselineManifest.Current;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BankBaselineManifestTest {
  @Test
  void bareDayMonthNumbersDoNotEstablishMoney() {
    var rent = new BigDecimal("12.01");
    var costs = new BigDecimal("25.02");
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "Rent periods 12.01 and 25.02", "PLN", rent, costs))
        .isFalse();
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "Rent periods 12.01 + 25.02", "PLN", rent, costs))
        .isFalse();
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "Rent 12.01 PLN and costs 25.02 PLN", "PLN", rent, costs))
        .isTrue();
  }

  @Test
  void unpaddedDayMonthNumbersRequireCurrencyMarkers() {
    var rent = new BigDecimal("12.10");
    var costs = new BigDecimal("25.20");
    assertThat(
            List.of(
                "Rent periods 12.1 and 25.2",
                "Rent periods 12.1 + 25.2",
                "Rent periods 12.1 + 25.2 PLN",
                "Rent periods 12.1 PLN + 25.2"))
        .allSatisfy(
            title ->
                assertThat(
                        BankBaselineManifestController.titleStatesSplit(title, "PLN", rent, costs))
                    .as(title)
                    .isFalse());
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "Rent 12.1 PLN + 25.2 PLN", "PLN", rent, costs))
        .isTrue();
  }

  @Test
  void itemizedCostsRequireTheLeadingClauseToNameRent() {
    var rent = new BigDecimal("3800");
    var costs = new BigDecimal("350");
    assertThat(List.of("Security deposit", "Rent security deposit", "Gift"))
        .allSatisfy(
            label ->
                assertThat(
                        BankBaselineManifestController.titleStatesSplit(
                            label + " + 100 PLN electricity + 250 PLN notary", "PLN", rent, costs))
                    .as(label)
                    .isFalse());
  }

  @Test
  void mixedTitleCanListCurrencyMarkedCostComponentsWithResidualRent() {
    var rent = new BigDecimal("3800");
    var costs = new BigDecimal("350");
    assertThat(List.of("PAYMENT FOR THE APARTMENT", "Rent", "Czynsz"))
        .allSatisfy(
            label ->
                assertThat(
                        BankBaselineManifestController.titleStatesSplit(
                            label + " + 100ZL PR\u0104D + 250ZL NOTARIUSZ", "PLN", rent, costs))
                    .as(label)
                    .isTrue());
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "PAYMENT FOR THE APARTMENT + invoice 100 + fee reference 250", "PLN", rent, costs))
        .isFalse();
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "PAYMENT FOR THE APARTMENT + 175ZL electricity + 175 PLN ELECTRICITY",
                "PLN",
                rent,
                costs))
        .isFalse();
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "PAYMENT FOR THE APARTMENT + 100ZL electricity + 250ZL notary + 20ZL water",
                "PLN",
                rent,
                costs))
        .isFalse();
  }

  @Test
  void mixedTitleRequiresMonetaryEvidenceRatherThanDatesOrInvoiceNumbers() {
    var rent = new BigDecimal("2025");
    var costs = new BigDecimal("125");
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "Rent for 2025-02, utility invoice 125", "PLN", rent, costs))
        .isFalse();
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "Rent 2025 PLN, utility 125 PLN", "PLN", rent, costs))
        .isTrue();
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "Rent and utility: 2025 + 125", "PLN", rent, costs))
        .isTrue();
    assertThat(
            BankBaselineManifestController.titleStatesSplit(
                "Rent 2 025,00; utility -125,00", "PLN", rent, costs))
        .isFalse();
  }

  private static final Booking OUT_1 = booking(1, "2031-01-31", "-400", "PLN");
  private static final Booking OUT_2 = booking(2, "2031-02-02", "-9", "PLN");
  private static final Booking IN = booking(3, "2031-02-05", "409", "PLN");

  @Test
  void categorylessAnnualExtraDoesNotRequireCreatingABudgetCategory() {
    var assignment =
        new BankBaselineManifest.BudgetAssignment(null, BankSpendingReview.Treatment.ANNUAL_EXTRA);
    assertThat(assignment.categoryId()).isNull();
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new BankBaselineManifest.BudgetAssignment(
                    null, BankSpendingReview.Treatment.RECURRING));
  }

  @Test
  void cancellationRequiresFullEarlierDebitsInTheRefundCurrency() {
    var full =
        List.of(
            new BankBaselineManifest.RefundLeg(OUT_1, new BigDecimal("400")),
            new BankBaselineManifest.RefundLeg(OUT_2, new BigDecimal("9")));
    assertThat(
            new BankBaselineManifest.SplitRefund(
                    "cancel", "Synthetic correspondence", false, IN, full, "Purchase cancelled")
                .cancellationReason())
        .isEqualTo("Purchase cancelled");
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new BankBaselineManifest.SplitRefund(
                    "cancel",
                    "Synthetic correspondence",
                    false,
                    booking(3, "2031-02-05", "408", "PLN"),
                    List.of(
                        full.getFirst(),
                        new BankBaselineManifest.RefundLeg(OUT_2, new BigDecimal("8"))),
                    "Purchase cancelled"))
        .withMessageContaining("full");
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                new BankBaselineManifest.SplitRefund(
                    "cancel",
                    "Synthetic correspondence",
                    false,
                    booking(3, "2031-02-01", "409", "PLN"),
                    full,
                    "Purchase cancelled"))
        .withMessageContaining("earlier");
  }

  @Test
  void matchesExplicitManyToOneCompensationAcrossMonths() {
    var preview =
        preview(
            new Compensation(
                "case-1", "Synthetic statement correspondence", false, List.of(OUT_1, OUT_2, IN)),
            Map.of(OUT_1, state(1), OUT_2, state(2), IN, state(3)));
    assertThat(preview.conflicts()).isEmpty();
    assertThat(preview.groups().getFirst().signedTotal()).isZero();
    assertThat(preview.groups().getFirst().before()).hasSize(3);
  }

  @Test
  void confirmsCleanFullyExcludedCompensationButProtectsMixedOrAssignedLegs() {
    var group = new Compensation("case-1", "Evidence", false, List.of(OUT_1, OUT_2, IN));
    var reason = new BankBaselineManifest.Exclusion("Prior owner evidence");
    var first = new Current(new EntryId(1L, 1), null, null, reason);
    var second = new Current(new EntryId(2L, 2), null, null, reason);
    var credit = new Current(new EntryId(3L, 3), null, null, reason);
    assertThat(preview(group, Map.of(OUT_1, first, OUT_2, second, IN, credit)).conflicts())
        .isEmpty();
    assertThat(preview(group, Map.of(OUT_1, first, OUT_2, second, IN, state(3))).conflicts())
        .isNotEmpty();
    var linked =
        new Current(
            credit.id(),
            null,
            new BankSpendingReview.Assignment(10L, BankSpendingReview.Treatment.RECURRING, null),
            reason);
    assertThat(preview(group, Map.of(OUT_1, first, OUT_2, second, IN, linked)).conflicts())
        .isNotEmpty();
  }

  @Test
  void rejectsUnmatchedEvidenceRatherThanGuessingFromAmount() {
    var preview =
        preview(
            new Compensation("case-1", "Synthetic evidence", false, List.of(OUT_1, OUT_2, IN)),
            Map.of(OUT_1, state(1), OUT_2, state(2)));
    assertThat(preview.conflicts())
        .contains("case-1: booking 3 does not match immutable statement evidence");
  }

  @Test
  void explicitlySupersededDecisionRemainsVisibleInPreview() {
    var booked = new Current(new EntryId(3L, 3), new Decision(Kind.INCOME, null), null, null);
    var states = Map.of(OUT_1, state(1), OUT_2, state(2), IN, booked);
    assertThat(
            preview(
                    new Compensation("case-1", "Evidence", false, List.of(OUT_1, OUT_2, IN)),
                    states)
                .conflicts())
        .isNotEmpty();
    var preview =
        preview(new Compensation("case-1", "Evidence", true, List.of(OUT_1, OUT_2, IN)), states);
    assertThat(preview.conflicts()).isEmpty();
    assertThat(preview.groups().getFirst().before().getLast().current()).isEqualTo(booked);
  }

  @Test
  void compensationCannotRemoveAnExistingPurchaseAdjustment() {
    var refund =
        new Current(new EntryId(3L, 3), new Decision(Kind.REFUND, new EntryId(9L, 1)), null, null);
    assertThat(
            preview(
                    new Compensation("case-1", "Evidence", true, List.of(OUT_1, OUT_2, IN)),
                    Map.of(OUT_1, state(1), OUT_2, state(2), IN, refund))
                .conflicts())
        .anyMatch(conflict -> conflict.contains("existing adjustment"));
  }

  @Test
  void rejectsMixedCurrencyEvenWhenTheNumbersBalance() {
    var otherCurrency = booking(3, "2031-02-05", "409", "EUR");
    assertThat(
            preview(
                    new Compensation(
                        "case-1", "Evidence", true, List.of(OUT_1, OUT_2, otherCurrency)),
                    Map.of(OUT_1, state(1), OUT_2, state(2), otherCurrency, state(3)))
                .conflicts())
        .contains(
            "case-1: compensation must balance in one currency with a single leg on one side");
  }

  @Test
  void assignmentAndExclusionRequireExplicitSupersessionOfTheirOwnConflictingEvidence() {
    var existing =
        new Current(
            new EntryId(1L, 1),
            new Decision(Kind.SPENDING, null),
            new BankSpendingReview.Assignment(10L, BankSpendingReview.Treatment.RECURRING, null),
            new BankBaselineManifest.Exclusion("Prior owner evidence"));
    var proposed =
        new BankBaselineManifest.ReviewAction(
            "outside",
            "New owner evidence",
            false,
            OUT_1,
            null,
            new BankBaselineManifest.BudgetAssignment(
                null, BankSpendingReview.Treatment.OUTSIDE_BUDGET),
            new BankBaselineManifest.Normalization(false, null));
    var conflicts = new java.util.ArrayList<String>();
    assertThat(
            BankBaselineManifest.reconcileReviewAction(proposed, existing, conflicts)
                .before()
                .current())
        .isEqualTo(existing);
    assertThat(conflicts).hasSize(2).allMatch(conflict -> conflict.contains("supersession"));
  }

  private static BankBaselineManifest.Reconciliation preview(
      Compensation group, Map<Booking, Current> states) {
    return BankBaselineManifest.reconcile(List.of(group), states::get, Map.of());
  }

  private static Current state(int ordinal) {
    return new Current(new EntryId(ordinal, ordinal), null, null, null);
  }

  private static Booking booking(int ordinal, String date, String amount, String currency) {
    return new Booking(
        "a".repeat(64),
        "synthetic",
        ordinal,
        LocalDate.parse(date),
        new BigDecimal(amount),
        currency);
  }
}
