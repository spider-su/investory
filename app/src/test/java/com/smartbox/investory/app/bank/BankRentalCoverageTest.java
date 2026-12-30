package com.smartbox.investory.app.bank;

import static org.assertj.core.api.Assertions.assertThat;

import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.RentalSplit;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.Test;

class BankRentalCoverageTest {
  @Test
  void mixedReceiptCoversOnlyTheExplicitRentalPeriod() {
    var period = LocalDate.of(2082, 2, 1);
    var item =
        new BankRentalCoverage.Item(
            71L,
            period,
            BankRentalCoverage.Purpose.RECEIPT,
            CurrencyType.PLN,
            new BigDecimal("135"),
            true,
            "Synthetic rent estimate",
            null);
    var booking =
        new BankBaselineManifest.Booking(
            "a".repeat(64),
            "synthetic-rent",
            1,
            period.plusMonths(1),
            new BigDecimal("150"),
            "PLN");
    var confirmedPeriod =
        new Decision(
            Kind.MIXED_RENTAL_RECEIPT,
            null,
            List.of(),
            71L,
            null,
            null,
            null,
            new RentalSplit(new BigDecimal("140"), BigDecimal.TEN, null, YearMonth.from(period)));
    var unknownPeriod =
        new Decision(
            Kind.MIXED_RENTAL_RECEIPT,
            null,
            List.of(),
            71L,
            null,
            null,
            null,
            new RentalSplit(new BigDecimal("140"), BigDecimal.TEN, null, null));
    assertThat(BankRentalCoverage.matches(item, booking, confirmedPeriod, null)).isTrue();
    assertThat(BankRentalCoverage.matches(item, booking, unknownPeriod, null)).isFalse();
  }

  @Test
  void unallocatedOperatingCostDoesNotReplacePropertyEvidence() {
    var period = LocalDate.of(2082, 2, 1);
    var booking =
        new BankBaselineManifest.Booking(
            "a".repeat(64), "synthetic-rent", 1, period.plusDays(4), new BigDecimal("-25"), "PLN");
    var estimate =
        new BankRentalCoverage.Item(
            71L,
            period,
            BankRentalCoverage.Purpose.OPERATING_COST,
            CurrencyType.PLN,
            new BigDecimal("25"),
            true,
            "Synthetic rental estimate",
            null);
    assertThat(
            BankRentalCoverage.matches(
                estimate, booking, new Decision(Kind.RENTAL_COST, null), null))
        .isFalse();
    assertThat(
            BankRentalCoverage.matches(
                estimate, booking, Decision.rental(Kind.RENTAL_COST, 71L), null))
        .isTrue();
  }

  @Test
  void onlyAnExplicitBookingForTheSameHoldingReplacesTheEstimate() {
    var period = LocalDate.of(2082, 2, 1);
    var expected =
        new BankRentalCoverage.Item(
            71L,
            period,
            BankRentalCoverage.Purpose.RECEIPT,
            CurrencyType.PLN,
            new BigDecimal("135"),
            true,
            "Synthetic rent estimate",
            null);
    var booking =
        new BankBaselineManifest.Booking(
            "a".repeat(64), "synthetic-rent", 1, period.plusDays(4), new BigDecimal("140"), "PLN");
    assertThat(
            BankRentalCoverage.matches(
                expected,
                booking,
                new Decision(Kind.RENTAL_RECEIPT, null, List.of(), 71L, null),
                null))
        .isTrue();
    assertThat(
            BankRentalCoverage.matches(
                expected,
                booking,
                new Decision(Kind.RENTAL_RECEIPT, null, List.of(), 72L, null),
                null))
        .isFalse();
    assertThat(BankRentalCoverage.matches(expected, booking, new Decision(Kind.INCOME, null), null))
        .isFalse();
  }
}
