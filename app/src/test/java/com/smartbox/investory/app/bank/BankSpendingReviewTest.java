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
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.Group;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.SpendingBudget;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BankSpendingReviewTest {
  @Test
  void configuredConditionsAreConjunctiveAndEqualSpecificityConflictsAreVisible() {
    var match =
        new BankSpendingReview.Conditions(
            BankSpendingReview.Direction.OUTGOING,
            7L,
            " cafe\u0301 ",
            BankSpendingReview.MatchMode.EXACT,
            BankSpendingReview.MatchMode.STARTS_WITH,
            false,
            " card\u00a0payment ",
            BankSpendingReview.MatchMode.EXACT,
            new BigDecimal("50"));
    var specific =
        new Rule(
            3,
            10L,
            null,
            "store",
            ANNUAL_EXTRA,
            new BigDecimal("20"),
            "PLN",
            match,
            Kind.SPENDING,
            null,
            null);
    var rival =
        new Rule(
            4,
            11L,
            null,
            "store",
            RECURRING,
            new BigDecimal("20"),
            "PLN",
            match,
            Kind.SPENDING,
            null,
            null);
    var broad = new Rule(1, 99, null, "store terminal", null, null, null);
    var facts =
        new BankSpendingReview.RuleFacts(
            7, null, "CAFÉ", "Store terminal", "CARD PAYMENT", new BigDecimal("-30"), "PLN");
    assertThat(BankSpendingReview.resolve(List.of(broad, specific), facts).winner())
        .isEqualTo(specific);
    assertThat(BankSpendingReview.resolve(List.of(specific, rival), facts).conflicts())
        .containsExactly(3L, 4L);
    var wrongOperation =
        new BankSpendingReview.RuleFacts(
            7, null, "CAFÉ", "Store terminal", "TRANSFER", new BigDecimal("-30"), "PLN");
    assertThat(BankSpendingReview.resolve(List.of(specific), wrongOperation).winner()).isNull();
    var overMaximum =
        new BankSpendingReview.RuleFacts(
            7, null, "CAFÉ", "Store terminal", "CARD PAYMENT", new BigDecimal("-51"), "PLN");
    assertThat(BankSpendingReview.resolve(List.of(specific), overMaximum).winner()).isNull();
  }

  @Test
  void annualExtraTreatmentDoesNotRequireARecurringCategory() {
    var booked = entry(1, "PLN", "-35");
    var result =
        BankSpendingReview.monitor(
            new SpendingBudget("Plan", List.of(), new BigDecimal("100"), BigDecimal.ZERO),
            AnnualBankCashFlows.review(
                2030, List.of(booked), Map.of(booked.id(), new Decision(Kind.SPENDING, null))),
            Map.of(booked.id(), new Assignment(null, ANNUAL_EXTRA, 1L)),
            Map.of(),
            LocalDate.of(2030, 1, 1),
            LocalDate.of(2030, 1, 31),
            1,
            false,
            true,
            Entry::amount);
    assertThat(result.unassignedCount()).isZero();
    assertThat(result.rows())
        .filteredOn(row -> "ANNUAL_EXTRA".equals(row.drillDownBucket()))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.actual()).isEqualByComparingTo("35");
              assertThat(row.variance()).isNull();
            });
  }

  @Test
  void keepsExplicitOutsideBudgetCashOutOfHouseholdVariance() {
    var household = entry(1, "PLN", "-40");
    var outside = entry(2, "PLN", "-55");
    var report =
        AnnualBankCashFlows.review(
            2030,
            List.of(household, outside),
            Map.of(
                household.id(), new Decision(Kind.SPENDING, null),
                outside.id(), new Decision(Kind.SPENDING, null)));
    var budget =
        new SpendingBudget(
            "Plan",
            List.of(new Group(1L, "Utilities", new BigDecimal("50"), 0, 10L, "Utilities")),
            BigDecimal.ZERO,
            BigDecimal.ZERO);
    var comparison =
        BankSpendingReview.monitor(
            budget,
            report,
            Map.of(
                household.id(),
                new Assignment(10L, RECURRING, null),
                outside.id(),
                new Assignment(null, BankSpendingReview.Treatment.OUTSIDE_BUDGET, null)),
            Map.of(10L, "Utilities"),
            LocalDate.of(2030, 1, 1),
            LocalDate.of(2030, 1, 31),
            1,
            false,
            true,
            Entry::amount);

    assertThat(comparison.total().actual()).isEqualByComparingTo("95");
    assertThat(comparison.total().variance()).isEqualByComparingTo("-10");
    assertThat(comparison.rows())
        .filteredOn(row -> "OUTSIDE_BUDGET".equals(row.drillDownBucket()))
        .singleElement()
        .satisfies(row -> assertThat(row.actual()).isEqualByComparingTo("55"));
  }

  @Test
  void splitRefundReducesBothCategoriesAndPreservesTheConvertedBookingTotal() {
    var purchase = entry(1, "EUR", "-2");
    var extra = entry(2, "EUR", "-2");
    var refund = entry(3, "EUR", "2");
    var report =
        AnnualBankCashFlows.review(
            2030,
            List.of(purchase, extra, refund),
            Map.of(
                purchase.id(), new Decision(Kind.SPENDING, null),
                extra.id(), new Decision(Kind.SPENDING, null),
                refund.id(),
                    Decision.split(
                        Kind.REFUND,
                        Map.of(purchase.id(), BigDecimal.ONE, extra.id(), BigDecimal.ONE))));
    var budget =
        new SpendingBudget(
            "Plan",
            List.of(new Group(1L, "Utilities", BigDecimal.TEN, 0, 10L, "Utilities")),
            BigDecimal.TEN,
            BigDecimal.ZERO);
    var comparison =
        BankSpendingReview.monitor(
            budget,
            report,
            Map.of(
                purchase.id(),
                new Assignment(10L, RECURRING, null),
                extra.id(),
                new Assignment(11L, ANNUAL_EXTRA, null)),
            Map.of(10L, "Utilities", 11L, "Extras"),
            LocalDate.of(2030, 1, 1),
            LocalDate.of(2030, 1, 31),
            1,
            true,
            true,
            entry ->
                entry
                    .amount()
                    .multiply(new BigDecimal("1.005"))
                    .setScale(2, java.math.RoundingMode.HALF_UP));

    assertThat(comparison.total().actual()).isEqualByComparingTo("2.01");
    assertThat(comparison.rows())
        .filteredOn(row -> row.label().equals("Utilities"))
        .singleElement()
        .satisfies(row -> assertThat(row.actual()).isEqualByComparingTo("1.00"));
    assertThat(comparison.rows())
        .filteredOn(row -> row.label().equals("Annual extras"))
        .singleElement()
        .satisfies(row -> assertThat(row.actual()).isEqualByComparingTo("1.01"));
  }

  @Test
  void estimateIsSeparateAndDisappearsWhenAReciprocalTransferIsVerified() {
    var confirmed =
        new Entry(
            new EntryId(1, 1),
            "source",
            "destination",
            LocalDate.of(2030, 1, 2),
            "PLN",
            new BigDecimal("-80"));
    var notConfirmed =
        new Entry(
            new EntryId(1, 2),
            "source",
            "destination",
            LocalDate.of(2030, 1, 3),
            "PLN",
            new BigDecimal("-40"));
    var reciprocal =
        new Entry(
            new EntryId(2, 1),
            "destination",
            "source",
            LocalDate.of(2030, 1, 3),
            "PLN",
            new BigDecimal("80"));
    var decisions = Map.of(confirmed.id(), new Decision(Kind.ESTIMATED_ALLOCATION, null));
    var budget =
        new SpendingBudget(
            "Budget",
            List.of(new Group(1L, "Groceries", new BigDecimal("50"), 0, 10L, "Groceries")),
            BigDecimal.ZERO,
            BigDecimal.ZERO);
    var assignments = Map.of(confirmed.id(), new Assignment(10L, RECURRING, null));
    var from = LocalDate.of(2030, 1, 1);
    var through = LocalDate.of(2030, 1, 31);
    var estimates =
        AnnualBankCashFlows.review(
            2030, List.of(confirmed, notConfirmed), decisions, Set.of("destination"));
    var result =
        BankSpendingReview.monitor(
            budget,
            estimates,
            assignments,
            Map.of(10L, "Groceries"),
            from,
            through,
            1,
            false,
            true,
            Entry::amount);
    assertThat(result.total().actual()).isEqualByComparingTo("0");
    assertThat(result.total().estimated()).isEqualByComparingTo("80");
    assertThat(result.total().variance()).isEqualByComparingTo("-50");
    assertThat(result.unclassifiedOutflow()).isEqualByComparingTo("40");
    var verified =
        AnnualBankCashFlows.review(
            2030, List.of(confirmed, notConfirmed, reciprocal), decisions, Set.of());
    var updated =
        BankSpendingReview.monitor(
            budget,
            verified,
            assignments,
            Map.of(10L, "Groceries"),
            from,
            through,
            1,
            false,
            true,
            Entry::amount);
    assertThat(updated.total().estimated()).isEqualByComparingTo("0");
    assertThat(updated.total().actual()).isEqualByComparingTo("0");
  }

  @Test
  void replacingWithdrawalEstimateWithCashDetailCountsOnlyTheDetailAndSeparateFee() {
    var withdrawal = entry(1, "PLN", "-120");
    var fee = entry(2, "PLN", "-3");
    var detail = entry(3, "PLN", "-75");
    var budget =
        new SpendingBudget(
            "Budget",
            List.of(new Group(1L, "Groceries", new BigDecimal("100"), 0, 10L, "Groceries")),
            BigDecimal.ZERO,
            BigDecimal.ZERO);
    var category = new Assignment(10L, RECURRING, null);
    var assignments = Map.of(withdrawal.id(), category, fee.id(), category, detail.id(), category);
    var from = LocalDate.of(2030, 1, 1);
    var through = from.plusDays(30);
    var estimated =
        AnnualBankCashFlows.review(
            2030,
            List.of(withdrawal, fee),
            Map.of(
                withdrawal.id(),
                new Decision(Kind.valueOf("ESTIMATED_WITHDRAWAL"), null),
                fee.id(),
                new Decision(Kind.SPENDING, null)));
    var before =
        BankSpendingReview.monitor(
            budget,
            estimated,
            assignments,
            Map.of(10L, "Groceries"),
            from,
            through,
            1,
            false,
            true,
            Entry::amount);
    assertThat(before.total().actual()).isEqualByComparingTo("3");
    assertThat(before.total().estimated()).isEqualByComparingTo("120");

    var covered =
        AnnualBankCashFlows.review(
            2030,
            List.of(withdrawal, fee, detail),
            Map.of(
                withdrawal.id(),
                new Decision(Kind.CASH_WITHDRAWAL, null),
                fee.id(),
                new Decision(Kind.SPENDING, null),
                detail.id(),
                new Decision(Kind.SPENDING, null)));
    var after =
        BankSpendingReview.monitor(
            budget,
            covered,
            assignments,
            Map.of(10L, "Groceries"),
            from,
            through,
            1,
            false,
            true,
            Entry::amount);
    assertThat(after.total().actual()).isEqualByComparingTo("78");
    assertThat(after.total().estimated()).isZero();
  }

  @Test
  void comparesBookedPeriodUsingSharedCategoriesAndKeepsUnscheduledExtrasSeparate() {
    var purchase = entry(1, "PLN", "-100");
    var refund = entry(2, "PLN", "20");
    var unassigned = entry(3, "PLN", "-30");
    var extra = entry(4, "PLN", "-50");
    var other = entry(5, "PLN", "-60");
    var february =
        new Entry(
            new EntryId(1, 6),
            "synthetic",
            null,
            LocalDate.of(2030, 2, 1),
            "PLN",
            new BigDecimal("-200"));
    var report =
        AnnualBankCashFlows.review(
            2030,
            List.of(purchase, refund, unassigned, extra, other, february),
            Map.of(
                purchase.id(),
                new Decision(Kind.SPENDING, null),
                refund.id(),
                new Decision(Kind.REFUND, purchase.id()),
                unassigned.id(),
                new Decision(Kind.SPENDING, null),
                extra.id(),
                new Decision(Kind.SPENDING, null),
                other.id(),
                new Decision(Kind.SPENDING, null),
                february.id(),
                new Decision(Kind.SPENDING, null)));
    var budget =
        new SpendingBudget(
            "Plan",
            List.of(new Group(1L, "Utilities", new BigDecimal("70"), 0, 10L, "Utilities")),
            new BigDecimal("500"),
            new BigDecimal("15"));
    var comparison =
        BankSpendingReview.monitor(
            budget,
            report,
            Map.of(
                purchase.id(),
                new Assignment(10L, RECURRING, null),
                unassigned.id(),
                new Assignment(null, RECURRING, null),
                extra.id(),
                new Assignment(10L, ANNUAL_EXTRA, null),
                other.id(),
                new Assignment(11L, RECURRING, null)),
            Map.of(10L, "Utilities", 11L, "Unbudgeted"),
            LocalDate.of(2030, 1, 1),
            LocalDate.of(2030, 1, 31),
            1,
            false,
            true,
            Entry::amount);

    assertThat(comparison.rows())
        .filteredOn(row -> Long.valueOf(10).equals(row.categoryId()))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.actual()).isEqualByComparingTo("80");
              assertThat(row.variance()).isEqualByComparingTo("10");
            });
    assertThat(comparison.rows())
        .filteredOn(row -> row.label().equals("Annual extras"))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.actual()).isEqualByComparingTo("50");
              assertThat(row.planned()).isNull();
            });
    assertThat(comparison.total().planned()).isEqualByComparingTo("85");
    assertThat(comparison.total().actual()).isEqualByComparingTo("220");
    assertThat(comparison.total().variance()).isEqualByComparingTo("85");
    assertThat(comparison.unassignedCount()).isEqualTo(1);
    assertThat(comparison.grossActual()).isEqualByComparingTo("240");
  }

  @Test
  void fullYearCountsTheAnnualExtrasBudgetAndBookedExtrasOnce() {
    var insurance = entry(1, "PLN", "-1000");
    var dental = entry(2, "PLN", "-500");
    var report =
        AnnualBankCashFlows.review(
            2030,
            List.of(insurance, dental),
            Map.of(
                insurance.id(), new Decision(Kind.SPENDING, null),
                dental.id(), new Decision(Kind.SPENDING, null)));
    var comparison =
        BankSpendingReview.monitor(
            new SpendingBudget(
                "Base",
                List.of(
                    new Group(
                        1L, "Living expenses", new BigDecimal("16000"), 0, 10L, "Living expenses")),
                new BigDecimal("60000"),
                BigDecimal.ZERO),
            report,
            Map.of(
                insurance.id(), new Assignment(11L, ANNUAL_EXTRA, null),
                dental.id(), new Assignment(12L, ANNUAL_EXTRA, null)),
            Map.of(10L, "Living expenses", 11L, "Insurance", 12L, "Dental"),
            LocalDate.of(2030, 1, 1),
            LocalDate.of(2030, 12, 31),
            12,
            true,
            true,
            Entry::amount);

    assertThat(comparison.rows())
        .filteredOn(row -> row.label().equals("Living expenses"))
        .singleElement()
        .satisfies(row -> assertThat(row.planned()).isEqualByComparingTo("192000"));
    assertThat(comparison.rows())
        .filteredOn(row -> row.label().equals("Annual extras"))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.planned()).isEqualByComparingTo("60000");
              assertThat(row.actual()).isEqualByComparingTo("1500");
            });
    assertThat(comparison.total().planned()).isEqualByComparingTo("252000");
    assertThat(comparison.total().actual()).isEqualByComparingTo("1500");
  }

  @Test
  void missingBookingFxMakesOnlyTheAffectedAmountsUnavailable() {
    var local = entry(1, "PLN", "-100");
    var foreign = entry(2, "USD", "-10");
    var report =
        AnnualBankCashFlows.review(
            2030,
            List.of(local, foreign),
            Map.of(
                local.id(),
                new Decision(Kind.SPENDING, null),
                foreign.id(),
                new Decision(Kind.SPENDING, null)));
    var comparison =
        BankSpendingReview.monitor(
            new SpendingBudget("Plan", List.of(), BigDecimal.ZERO, BigDecimal.ZERO),
            report,
            Map.of(
                local.id(), new Assignment(10L, RECURRING, null),
                foreign.id(), new Assignment(null, RECURRING, null)),
            Map.of(10L, "Utilities"),
            LocalDate.of(2030, 1, 1),
            LocalDate.of(2030, 1, 31),
            1,
            false,
            true,
            entry -> {
              if (entry.currency().equals("USD")) {
                throw new CurrencyConversionUnavailableException("Missing USD rate");
              }
              return entry.amount();
            });

    assertThat(comparison.missingFxCount()).isEqualTo(1);
    assertThat(comparison.total().actual()).isNull();
    assertThat(comparison.total().variance()).isNull();
    assertThat(comparison.rows())
        .filteredOn(row -> "Utilities".equals(row.label()))
        .singleElement()
        .satisfies(row -> assertThat(row.actual()).isEqualByComparingTo("100"));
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
        .isEqualTo(exact);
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
