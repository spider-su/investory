package com.smartbox.investory.profile.application;

import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.ESTIMATED_ALLOCATION;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.EXCEPTIONAL;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.FX_EXCHANGE;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.INCOME;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.INVESTMENT_FUNDING;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.REFUND;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.REIMBURSEMENT;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.SPENDING;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.TAX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AnnualBankCashFlowsTest {
  @Test
  void mixedRentalReceiptKeepsOneBookingAndRecognizesBothPartsOnBookingDate() {
    var credit = entry(1, "main", null, "2025-02-03", "4150");
    var decision =
        new Decision(
            Kind.MIXED_RENTAL_RECEIPT,
            null,
            List.of(),
            10L,
            null,
            null,
            null,
            new AnnualBankCashFlows.RentalSplit(
                new BigDecimal("3800"), new BigDecimal("350"), null, YearMonth.of(2025, 1)));
    var report = AnnualBankCashFlows.review(2025, List.of(credit), Map.of(credit.id(), decision));

    assertThat(report.bookings()).hasSize(1);
    assertThat(report.bookings().getFirst().entry()).isEqualTo(credit);
    assertThat(report.totals().get("PLN").cashChange()).isEqualByComparingTo("4150");
    assertThat(report.totals().get("PLN").rentalReceipts()).isEqualByComparingTo("3800");
    assertThat(report.totals().get("PLN").rentalOperatingCosts()).isEqualByComparingTo("-350");
    assertThat(report.monthlyBreakdowns().getFirst().month()).isEqualTo(YearMonth.of(2025, 2));
    assertThat(report.monthlyBreakdowns().getFirst().flows().rentalCostCash())
        .isEqualByComparingTo("350");
    assertThat(report.normalizedTotals(Entry::amount, Set.of(credit.id())).cashChange()).isZero();
    var converted =
        report.normalizedTotals(
            part ->
                part.amount()
                    .multiply(new BigDecimal("0.00518"))
                    .setScale(2, java.math.RoundingMode.HALF_UP));
    assertThat(converted.cashChange()).isEqualByComparingTo("21.50");
    assertThat(converted.rentalOperatingCosts()).isEqualByComparingTo("-1.82");
    assertThat(converted.rentalReceipts().subtract(converted.rentalOperatingCosts()))
        .isEqualByComparingTo(converted.cashChange());
    assertThat(
            AnnualBankCashFlows.review(
                    2025,
                    List.of(credit.withAmount(new BigDecimal("4100"))),
                    Map.of(credit.id(), decision))
                .needsReview())
        .containsExactly(credit.id());
  }

  @Test
  void categoryReimbursementsAreSignedSpendingWithoutOriginalLinks() {
    var credit = entry(1, "main", null, "2025-01-31", "4717");
    var correction = entry(2, "main", null, "2025-02-03", "-17");
    var decision = new Decision(Kind.CATEGORY_REIMBURSEMENT, null);
    var report =
        AnnualBankCashFlows.review(
            2025,
            List.of(credit, correction),
            Map.of(credit.id(), decision, correction.id(), decision));
    assertThat(report.totals().get("PLN").spending()).isEqualByComparingTo("-4700");
    assertThat(report.totals().get("PLN").income()).isZero();
    assertThat(report.adjustmentAllocations()).isEmpty();
    assertThat(report.spendingAmounts(report.bookings().getLast()))
        .containsEntry(correction.id(), correction.amount());
  }

  @Test
  void unallocatedRentalCostsAndTheirRefundsAreResolvedOutsideHouseholdSpending() {
    var cost = entry(1, "main", null, "2026-01-31", "-85");
    var refund = entry(2, "main", null, "2026-02-03", "24");
    var assigned = entry(3, "main", null, "2026-02-04", "-10");
    var receipt = entry(4, "main", null, "2026-02-05", "150");
    var report =
        AnnualBankCashFlows.review(
            2026,
            List.of(cost, refund, assigned, receipt),
            Map.of(
                cost.id(),
                new Decision(Kind.RENTAL_COST, null),
                refund.id(),
                new Decision(Kind.REFUND, cost.id()),
                assigned.id(),
                Decision.rental(Kind.RENTAL_COST, 10),
                receipt.id(),
                Decision.rental(Kind.RENTAL_RECEIPT, 10)));

    var totals = report.totals().get("PLN");
    assertThat(totals.rentalOperatingCosts()).isEqualByComparingTo("71");
    assertThat(totals.rentalReceipts()).isEqualByComparingTo("150");
    assertThat(totals.spending()).isZero();
    assertThat(totals.unclassifiedCount()).isZero();
    assertThat(report.adjustmentOriginals()).containsEntry(refund.id(), cost.id());
  }

  @Test
  void rentalRefundOffsetsRentalCostsWithoutFundingHouseholdOrIncreasingRent() {
    var cost = entry(1, "main", null, "2026-01-31", "-85");
    var refund = entry(2, "main", null, "2026-02-03", "24");
    var report =
        AnnualBankCashFlows.review(
            2026,
            List.of(cost, refund),
            Map.of(
                cost.id(),
                Decision.rental(Kind.RENTAL_COST, 10),
                refund.id(),
                new Decision(Kind.REFUND, cost.id())));
    assertThat(report.adjustmentOriginals()).containsEntry(refund.id(), cost.id());
    assertThat(report.spendingAmounts(report.bookings().getLast())).isEmpty();
    assertThat(report.totals().get("PLN").rentalOperatingCosts()).isEqualByComparingTo("61");
    assertThat(report.totals().get("PLN").rentalReceipts()).isZero();
    assertThat(report.totals().get("PLN").spending()).isZero();
    assertThat(report.monthlyBreakdowns().getLast().flows().rentalCostCash())
        .isEqualByComparingTo("24");
  }

  @Test
  void lateReciprocalEvidenceTakesPrecedenceOverRuleButNotManualDecision() {
    var debit = entry(1, "main", "secondary", "2026-01-02", "-30");
    var credit = entry(2, "secondary", "main", "2026-01-03", "30");
    var automatic = new Decision(Kind.SPENDING, null, List.of(), null, null, 2L);
    var manual = new Decision(Kind.SPENDING, null);
    assertThat(
            AnnualBankCashFlows.review(2026, List.of(debit, credit), Map.of(debit.id(), automatic))
                .bookings())
        .extracting(AnnualBankCashFlows.ClassifiedBooking::kind)
        .containsExactly(Kind.OWNED_TRANSFER, Kind.OWNED_TRANSFER);
    assertThat(
            AnnualBankCashFlows.review(2026, List.of(debit, credit), Map.of(debit.id(), manual))
                .bookings())
        .extracting(AnnualBankCashFlows.ClassifiedBooking::kind)
        .containsExactly(Kind.SPENDING, Kind.REVIEW);
  }

  @Test
  void lateReciprocalEvidenceDoesNotLeaveARefundWithoutItsPurchase() {
    var debit = entry(1, "main", "secondary", "2026-01-02", "-30");
    var credit = entry(2, "secondary", "main", "2026-01-03", "30");
    var refund = entry(3, "main", null, "2026-01-04", "5");
    var decisions =
        Map.of(
            debit.id(), new Decision(Kind.SPENDING, null, List.of(), null, null, 2L),
            refund.id(), new Decision(Kind.REFUND, debit.id()));
    assertThat(
            AnnualBankCashFlows.review(2026, List.of(debit, refund), decisions)
                .adjustmentAllocations())
        .containsKey(refund.id());
    var reconciled = AnnualBankCashFlows.review(2026, List.of(debit, credit, refund), decisions);
    assertThat(reconciled.adjustmentAllocations()).isEmpty();
    assertThat(reconciled.needsReview()).containsExactly(refund.id());
  }

  @Test
  void separatesMonthlyFlowsWithoutReassigningCrossYearBookings() {
    var purchase = entry(1, "main", null, "2026-12-31", "-50");
    var refund = entry(2, "main", null, "2027-01-02", "20");
    var outgoing = entry(3, "main", "secondary", "2026-12-31", "-30");
    var incoming = entry(4, "secondary", "main", "2027-01-02", "30");
    var income = entry(5, "main", null, "2027-01-03", "120");
    var allocation = entry(6, "main", "uncovered", "2027-01-03", "-10");
    var tax = entry(7, "main", null, "2027-01-03", "-15");
    var exceptional = entry(8, "main", null, "2027-01-03", "-40");
    var decisions =
        Map.of(
            purchase.id(), new Decision(SPENDING, null),
            refund.id(), new Decision(REFUND, purchase.id()),
            income.id(), new Decision(INCOME, null),
            allocation.id(), new Decision(ESTIMATED_ALLOCATION, null),
            tax.id(), new Decision(TAX, null),
            exceptional.id(), new Decision(EXCEPTIONAL, null));
    var report =
        AnnualBankCashFlows.review(
            2027,
            List.of(exceptional, tax, allocation, income, incoming, outgoing, refund, purchase),
            decisions,
            Set.of("uncovered"));

    assertThat(report.monthlyBreakdowns()).hasSize(1);
    var january = report.monthlyBreakdowns().getFirst();
    assertThat(january.month()).isEqualTo(YearMonth.of(2027, 1));
    assertThat(january.currency()).isEqualTo("PLN");
    assertThat(january.flows().cashChange()).isEqualByComparingTo("105");
    assertThat(january.flows().income()).isEqualByComparingTo("120");
    assertThat(january.flows().spendingCash()).isZero();
    assertThat(january.flows().refunds()).isEqualByComparingTo("20");
    assertThat(january.flows().estimatedAllocationCash()).isEqualByComparingTo("-10");
    assertThat(january.flows().taxCash()).isEqualByComparingTo("-15");
    assertThat(january.flows().transfers()).isEqualByComparingTo("30");
    assertThat(january.flows().exceptional()).isEqualByComparingTo("-40");
    assertThat(january.flows().byKind().values().stream().reduce(BigDecimal.ZERO, BigDecimal::add))
        .isEqualByComparingTo(january.flows().cashChange());
    assertThat(report.needsReview()).isEmpty();
    assertThat(report.averageMonthlyBreakdowns().get("PLN").income()).isEqualByComparingTo("10");
  }

  @Test
  void reportsGrossUnclassifiedBookingsEvenWhenTheirSignedCashCancels() {
    var credit = entry(1, "main", null, "2026-01-02", "12");
    var debit = entry(2, "main", null, "2026-01-03", "-12");
    var zero = entry(3, "main", null, "2026-02-02", "0");
    var income = entry(4, "main", null, "2026-02-03", "120");
    var report =
        AnnualBankCashFlows.review(
            2026,
            List.of(credit, debit, zero, income),
            Map.of(income.id(), new Decision(INCOME, null)));

    var total = report.totals().get("PLN");
    assertThat(total.unclassifiedCash()).isZero();
    assertThat(total.unclassifiedCredits()).isEqualByComparingTo("12");
    assertThat(total.unclassifiedDebits()).isEqualByComparingTo("12");
    assertThat(total.unclassifiedCount()).isEqualTo(3);
    assertThat(total.income().add(total.unclassifiedCash()))
        .isEqualByComparingTo(total.cashChange());
    var january = report.monthlyBreakdowns().getFirst().flows();
    assertThat(january.unclassifiedCash()).isZero();
    assertThat(january.unclassifiedCredits()).isEqualByComparingTo("12");
    assertThat(january.unclassifiedDebits()).isEqualByComparingTo("12");
    assertThat(january.unclassifiedCount()).isEqualTo(2);
    assertThat(report.annualBreakdowns().get("PLN").unclassifiedCount()).isEqualTo(3);
    var average = report.averageMonthlyBreakdowns().get("PLN");
    assertThat(average.unclassifiedCredits()).isEqualByComparingTo("1");
    assertThat(average.unclassifiedDebits()).isEqualByComparingTo("1");
    assertThat(average.unclassifiedCount()).isZero();
  }

  @Test
  void expandsExclusionsAcrossYearsOnlyForValidLinkedAdjustments() {
    var purchase = entry(1, "main", null, "2025-12-31", "-50");
    var refund = entry(2, "main", null, "2026-01-02", "20");
    var reimbursement = entry(3, "main", null, "2026-02-03", "30");
    var overRefund = entry(4, "main", null, "2026-02-04", "10");
    var entries = List.of(purchase, refund, reimbursement, overRefund);
    var decisions =
        Map.of(
            purchase.id(), new Decision(SPENDING, null),
            refund.id(), new Decision(REFUND, purchase.id()),
            reimbursement.id(), new Decision(REIMBURSEMENT, purchase.id()),
            overRefund.id(), new Decision(REFUND, purchase.id()));
    var before = AnnualBankCashFlows.review(2025, entries, decisions);
    var after = AnnualBankCashFlows.review(2026, entries, decisions);

    assertThat(before.effectiveExclusions(Set.of(refund.id()))).containsExactly(purchase.id());
    assertThat(after.effectiveExclusions(Set.of(purchase.id())))
        .containsExactlyInAnyOrder(refund.id(), reimbursement.id());
    assertThat(after.effectiveExclusions(Set.of(overRefund.id()))).containsExactly(overRefund.id());
    var normalized = after.normalizedTotals(Entry::amount, Set.of(refund.id()));
    assertThat(normalized.cashChange()).isEqualByComparingTo("10");
    assertThat(normalized.spending()).isZero();
    assertThat(normalized.unclassifiedCash()).isEqualByComparingTo("10");
    assertThat(after.normalizedTotals(Entry::amount).cashChange()).isEqualByComparingTo("60");
  }

  @Test
  void recognizesInvestmentDestinationsButPreservesReciprocalOwnedTransfers() {
    var funding = entry(1, "main", "broker", "2026-01-02", "-20");
    var estimate = entry(2, "main", "broker", "2026-01-02", "-15");
    var purchase = entry(3, "main", "broker", "2026-01-02", "-10");
    var transfer = entry(4, "main", "broker", "2026-01-02", "-30");
    var reciprocal = entry(5, "broker", "main", "2026-01-03", "30");
    var familyDebit = entry(6, "main", "family", "2026-01-02", "-50");
    var familyCredit = entry(7, "family", "main", "2026-01-03", "50");
    var manualFunding = entry(8, "broker", "main", "2026-01-04", "5");
    var exchange = entry(9, "main", null, "2026-01-04", "10");
    var zeroExchange = entry(10, "main", null, "2026-01-04", "0");
    var report =
        AnnualBankCashFlows.review(
            2026,
            List.of(
                funding,
                estimate,
                purchase,
                transfer,
                reciprocal,
                familyDebit,
                familyCredit,
                manualFunding,
                exchange,
                zeroExchange),
            Map.of(
                estimate.id(), new Decision(ESTIMATED_ALLOCATION, null),
                purchase.id(), new Decision(SPENDING, null),
                manualFunding.id(), new Decision(INVESTMENT_FUNDING, null),
                exchange.id(), new Decision(FX_EXCHANGE, null),
                zeroExchange.id(), new Decision(FX_EXCHANGE, null)),
            Set.of("broker", "family"),
            Set.of("family"),
            Set.of("broker"));

    assertThat(report.needsReview())
        .containsExactly(familyDebit.id(), familyCredit.id(), zeroExchange.id());
    var january = report.monthlyBreakdowns().getFirst().flows();
    assertThat(january.investmentFunding()).isEqualByComparingTo("-30");
    assertThat(january.fxExchange()).isEqualByComparingTo("10");
    assertThat(january.estimatedAllocationCash()).isZero();
    assertThat(january.spendingCash()).isEqualByComparingTo("-10");
    assertThat(january.byKind()).containsKey(AnnualBankCashFlows.Kind.OWNED_TRANSFER);
    var total = report.totals().get("PLN");
    assertThat(total.investmentFunding()).isEqualByComparingTo("-30");
    assertThat(total.fxExchange()).isEqualByComparingTo("10");
    assertThat(total.cashChange())
        .isEqualByComparingTo(
            total
                .income()
                .subtract(total.spending())
                .subtract(total.estimatedSpending())
                .subtract(total.tax())
                .add(total.transfers())
                .add(total.exceptional())
                .add(total.investmentFunding())
                .add(total.fxExchange())
                .add(total.unclassifiedCash()));
  }

  @Test
  void normalizedExclusionKeepsFactualCashAndCrossYearClassification() {
    var purchase = entry(1, "main", null, "2026-12-31", "-50");
    var refund = entry(2, "main", null, "2027-01-02", "20");
    var report =
        AnnualBankCashFlows.review(
            2027,
            List.of(purchase, refund),
            Map.of(
                purchase.id(), new Decision(SPENDING, null),
                refund.id(), new Decision(REFUND, purchase.id())));

    assertThat(report.totals().get("PLN").cashChange()).isEqualByComparingTo("20");
    assertThat(report.totals().get("PLN").spending()).isEqualByComparingTo("-20");
    assertThat(report.needsReview()).isEmpty();
    assertThat(report.normalizedTotals(Entry::amount, Set.of(refund.id())).cashChange()).isZero();
    assertThat(report.normalizedTotals(Entry::amount).cashChange()).isEqualByComparingTo("20");
  }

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

  @Test
  void allocatesOneRefundAcrossOriginalsWithoutConsumingCapsOnRejectedRows() {
    var first = entry(1, "main", null, "2026-12-10", "-50");
    var second = entry(2, "main", null, "2027-01-10", "-80");
    var refund = entry(3, "main", null, "2027-02-10", "100");
    var invalid = entry(4, "main", null, "2027-02-11", "20");
    var remaining = entry(5, "main", null, "2027-03-10", "20");
    var allocations = Map.of(first.id(), new BigDecimal("40"), second.id(), new BigDecimal("60"));
    var report =
        AnnualBankCashFlows.review(
            2027,
            List.of(first, second, refund, invalid, remaining),
            Map.of(
                first.id(), new Decision(SPENDING, null),
                second.id(), new Decision(SPENDING, null),
                refund.id(), Decision.split(REFUND, allocations),
                invalid.id(),
                    Decision.split(
                        REFUND,
                        Map.of(first.id(), new BigDecimal("11"), second.id(), new BigDecimal("9"))),
                remaining.id(), new Decision(REFUND, second.id())));

    assertThat(report.adjustmentAllocations().get(refund.id())).isEqualTo(allocations);
    assertThat(report.needsReview()).containsExactly(invalid.id());
    assertThat(report.totals().get("PLN").cashChange()).isEqualByComparingTo("60");
    assertThat(report.totals().get("PLN").spending()).isEqualByComparingTo("-40");
    assertThat(report.effectiveExclusions(Set.of(first.id())))
        .containsExactlyInAnyOrder(second.id(), refund.id(), remaining.id());
  }

  @Test
  void keepsRentalBusinessAndWithdrawalCashSeparateFromHouseholdIncomeAndSpending() {
    var rent = entry(1, "main", null, "2027-01-10", "400");
    var operatingCost = entry(2, "main", null, "2027-01-11", "-55");
    var proxy = entry(3, "main", null, "2027-01-12", "90");
    var withdrawal = entry(4, "main", null, "2027-01-13", "-80");
    var unlinked = entry(5, "main", null, "2027-01-14", "10");
    var report =
        AnnualBankCashFlows.review(
            2027,
            List.of(rent, operatingCost, proxy, withdrawal, unlinked),
            Map.of(
                rent.id(), Decision.rental(AnnualBankCashFlows.Kind.RENTAL_RECEIPT, 10),
                operatingCost.id(), Decision.rental(AnnualBankCashFlows.Kind.RENTAL_COST, 10),
                proxy.id(), Decision.businessFunding(AnnualBankCashFlows.FundingPurpose.CAPITAL),
                withdrawal.id(), new Decision(AnnualBankCashFlows.Kind.CASH_WITHDRAWAL, null),
                unlinked.id(), new Decision(AnnualBankCashFlows.Kind.RENTAL_RECEIPT, null)));

    var totals = report.totals().get("PLN");
    assertThat(totals.cashChange()).isEqualByComparingTo("365");
    assertThat(totals.rentalReceipts()).isEqualByComparingTo("400");
    assertThat(totals.rentalOperatingCosts()).isEqualByComparingTo("55");
    assertThat(totals.businessFunding()).isEqualByComparingTo("90");
    assertThat(totals.cashWithdrawals()).isEqualByComparingTo("80");
    assertThat(totals.spending()).isZero();
    assertThat(totals.income()).isZero();
    assertThat(report.needsReview()).containsExactly(unlinked.id());
  }

  @Test
  void confirmedWithdrawalIsEstimatedWithoutAnOwnedDestinationOrBookedConsumption() {
    var withdrawal = entry(1, "main", null, "2026-01-03", "-120");
    var fee = entry(2, "main", null, "2026-01-03", "-3");
    var kind = AnnualBankCashFlows.Kind.valueOf("ESTIMATED_WITHDRAWAL");
    var report =
        AnnualBankCashFlows.review(
            2026,
            List.of(withdrawal, fee),
            Map.of(
                withdrawal.id(), new Decision(kind, null), fee.id(), new Decision(SPENDING, null)),
            Set.of());
    assertThat(report.bookings())
        .extracting(AnnualBankCashFlows.ClassifiedBooking::kind)
        .containsExactly(kind, SPENDING);
    assertThat(report.totals().get("PLN").spending()).isEqualByComparingTo("3");
    assertThat(report.totals().get("PLN").estimatedSpending()).isEqualByComparingTo("120");
    assertThat(report.totals().get("PLN").cashChange()).isEqualByComparingTo("-123");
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
