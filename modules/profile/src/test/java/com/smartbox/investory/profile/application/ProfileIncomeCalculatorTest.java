package com.smartbox.investory.profile.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.smartbox.investory.investment.api.portfolio.BrokerageIncomeSnapshot;
import com.smartbox.investory.investment.api.reporting.InvestmentIncomeSummaryReader.InvestmentIncomeSummary;
import com.smartbox.investory.profile.api.model.ProfileIncomeSummary;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class ProfileIncomeCalculatorTest {
  private static final LocalDate AS_OF = LocalDate.of(2026, 6, 1);

  @Test
  void requiredCurrencyNormalizationRejectsMissingMoneyOrCurrency() {
    var normalizer = new ProfileCurrencyNormalizer(mock());

    assertThatThrownBy(() -> normalizer.toBase(null, CurrencyType.USD, CurrencyType.EUR, AS_OF))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("Profile monetary value");
    assertThatThrownBy(() -> normalizer.toBase(BigDecimal.ONE, null, CurrencyType.EUR, AS_OF))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("Profile monetary source currency");
  }

  @Test
  void passesInvestmentOwnedProjectionAndAssumptionThroughUnchanged() {
    var market =
        new InvestmentIncomeSummary(
            true,
            CurrencyType.USD,
            new BigDecimal("143900"),
            new BigDecimal("10073"),
            new BigDecimal("0.07"),
            new BigDecimal("1200"),
            new BigDecimal("5036.50"),
            new BigDecimal("0.238"));

    var result =
        new ProfileIncomeCalculator(new ProfileCurrencyNormalizer(mock()))
            .calculate(market, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("143900"), null);

    assertThat(result.investmentIncomeBase()).isEqualByComparingTo("143900");
    assertThat(result.expectedAnnualInvestmentResult()).isEqualByComparingTo("10073");
    assertThat(result.expectedAnnualReturn()).isEqualByComparingTo("0.07");
    assertThat(result.investmentResultYtd()).isEqualByComparingTo("1200");
    assertThat(result.marketNetIncomeYtd()).isEqualByComparingTo("972");
    assertThat(result.marketNetAnnualIncome()).isEqualByComparingTo("8159.13");
    assertThat(result.combinedNetAnnualIncome()).isEqualByComparingTo("8159.13");
  }

  @Test
  void preservesInvestmentLossWithoutImpliedProfitTaxCredit() {
    var market =
        new InvestmentIncomeSummary(
            true,
            CurrencyType.PLN,
            new BigDecimal("10000"),
            new BigDecimal("-500"),
            new BigDecimal("-0.05"),
            new BigDecimal("-250"),
            new BigDecimal("-200"),
            BigDecimal.ONE);

    var result =
        new ProfileIncomeCalculator(new ProfileCurrencyNormalizer(mock()))
            .calculate(
                market, new BigDecimal("200"), BigDecimal.ONE, new BigDecimal("10000"), null);

    assertThat(result.marketNetIncomeYtd()).isEqualByComparingTo("-250");
    assertThat(result.marketNetAnnualIncome()).isEqualByComparingTo("-500");
    assertThat(result.combinedNetAnnualIncome()).isEqualByComparingTo("-300");
  }

  @Test
  void includesPriceGrowthInProjectedMonthlyBalance() {
    var market =
        new InvestmentIncomeSummary(
            true,
            CurrencyType.PLN,
            new BigDecimal("640000"),
            new BigDecimal("76800"),
            new BigDecimal("0.12"),
            new BigDecimal("50000"),
            new BigDecimal("64000"),
            new BigDecimal("0.78125"));

    var result =
        new ProfileIncomeCalculator(new ProfileCurrencyNormalizer(mock()))
            .calculate(
                market,
                new BigDecimal("190000"),
                new BigDecimal("4360000"),
                new BigDecimal("5000000"),
                null);

    assertThat(result.marketNetAnnualIncome()).isEqualByComparingTo("62208");
    assertThat(result.combinedNetAnnualIncome()).isEqualByComparingTo("252208");
    assertThat(
            result
                .combinedNetAnnualIncome()
                .divide(new BigDecimal("12"), 2, java.math.RoundingMode.HALF_UP))
        .isEqualByComparingTo("21017.33");
    assertThat(result.combinedNetAnnualIncome().subtract(new BigDecimal("252000"))).isPositive();
  }

  @Test
  void annualizesCalendarIncomeAndCombinesLongTermIncome() {
    var snapshot =
        new BrokerageIncomeSnapshot(
            CurrencyType.USD,
            LocalDate.of(2026, 1, 1),
            AS_OF,
            new BigDecimal("1800"),
            new BigDecimal("2200"),
            new BigDecimal("100"),
            new BigDecimal("20"),
            new BigDecimal("10"));

    ProfileIncomeSummary result =
        new ProfileIncomeCalculator(new ProfileCurrencyNormalizer(mock()))
            .calculate(
                new BigDecimal("110"),
                snapshot,
                CurrencyType.USD,
                new BigDecimal("2000"),
                new BigDecimal("260"),
                new BigDecimal("3000"),
                new BigDecimal("5000"),
                CurrencyType.USD,
                AS_OF);

    assertThat(result.marketAnnualIncome()).isEqualByComparingTo("264.14473684");
    assertThat(result.marketNetIncomeYtd()).isEqualByComparingTo("110");
    assertThat(result.marketNetAnnualIncome()).isEqualByComparingTo("264.14473684");
    assertThat(result.combinedNetAnnualIncome()).isEqualByComparingTo("524.14473684");
    assertThat(result.combinedAnnualIncome()).isEqualByComparingTo("524.14473684");
    assertThat(result.marketNetYield()).isEqualByComparingTo("0.13207237");
    assertThat(result.combinedNetYield()).isEqualByComparingTo("0.10482895");
  }

  @Test
  void annualizesThreeMonthYtdIncomeBeforeCombiningWithAnnualLongTermIncome() {
    var snapshot =
        new BrokerageIncomeSnapshot(
            CurrencyType.USD,
            LocalDate.of(2026, 1, 1),
            LocalDate.of(2026, 3, 31),
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO);
    var result =
        new ProfileIncomeCalculator(new ProfileCurrencyNormalizer(mock()))
            .calculate(
                new BigDecimal("900"),
                snapshot,
                CurrencyType.USD,
                new BigDecimal("10000"),
                new BigDecimal("120"),
                new BigDecimal("1000"),
                new BigDecimal("11000"),
                CurrencyType.USD,
                LocalDate.of(2026, 3, 31));

    assertThat(result.marketAnnualIncome()).isEqualByComparingTo("3650");
    assertThat(result.combinedAnnualIncome()).isEqualByComparingTo("3770");
    assertThat(result.marketIncomeYtd()).isEqualByComparingTo("900");
  }

  @Test
  void clipsIncomePeriodToCurrentCalendarYearAndObservationDate() {
    var snapshot =
        new BrokerageIncomeSnapshot(
            CurrencyType.USD,
            LocalDate.of(2025, 10, 1),
            LocalDate.of(2026, 12, 31),
            new BigDecimal("1000"),
            new BigDecimal("1000"),
            new BigDecimal("100"),
            BigDecimal.ZERO,
            BigDecimal.ZERO);

    var result =
        new ProfileIncomeCalculator(new ProfileCurrencyNormalizer(mock()))
            .calculate(
                new BigDecimal("100"),
                snapshot,
                CurrencyType.USD,
                new BigDecimal("1000"),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal("1000"),
                CurrencyType.USD,
                AS_OF);

    assertThat(result.marketAnnualIncome()).isEqualByComparingTo("240.13157895");
  }

  @Test
  void returnsZeroAnnualIncomeForAnInvalidObservedPeriod() {
    var snapshot =
        new BrokerageIncomeSnapshot(
            CurrencyType.USD,
            LocalDate.of(2026, 7, 1),
            LocalDate.of(2026, 7, 31),
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO);

    var result =
        new ProfileIncomeCalculator(new ProfileCurrencyNormalizer(mock()))
            .calculate(
                new BigDecimal("100"),
                snapshot,
                CurrencyType.USD,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                CurrencyType.USD,
                AS_OF);

    assertThat(result.marketAnnualIncome()).isZero();
  }

  @Test
  void convertsIncomeBasisAndFallsBackToOneAvailableBoundaryValue() {
    var rates = mock(com.smartbox.investory.shared.currency.CurrencyConversion.class);
    when(rates.convertToBaseCurrency(
            eq(new BigDecimal("1000")), eq(CurrencyType.USD), eq(CurrencyType.EUR), eq(AS_OF)))
        .thenReturn(new BigDecimal("1100"));
    when(rates.convertToBaseCurrency(
            eq(BigDecimal.ZERO), eq(CurrencyType.USD), eq(CurrencyType.EUR), eq(AS_OF)))
        .thenReturn(BigDecimal.ZERO);
    var snapshot =
        new BrokerageIncomeSnapshot(
            CurrencyType.EUR,
            AS_OF,
            AS_OF,
            new BigDecimal("1000"),
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO);

    var result =
        new ProfileIncomeCalculator(new ProfileCurrencyNormalizer(rates))
            .calculate(
                new BigDecimal("110"),
                snapshot,
                CurrencyType.EUR,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal("1100"),
                CurrencyType.USD,
                AS_OF);

    assertThat(result.marketNetYield()).isEqualByComparingTo("36.5");
  }
}
