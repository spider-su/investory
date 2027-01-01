package com.smartbox.investory.investment.tax;

import static com.smartbox.investory.investment.tax.AnnualTaxOptimizer.Side.*;
import static com.smartbox.investory.investment.tax.AnnualTaxOptimizer.Wrapper.*;
import static org.junit.jupiter.api.Assertions.*;

import com.smartbox.investory.investment.port.fx.TaxRateHistoryProvider.Observation;
import com.smartbox.investory.investment.tax.AnnualTaxOptimizer.*;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class AnnualTaxOptimizerTest {
  private final AnnualTaxOptimizer optimizer = new AnnualTaxOptimizer();

  private static BigDecimal d(String n) {
    return new BigDecimal(n);
  }

  private static LocalDate date(String n) {
    return LocalDate.parse(n);
  }

  private static Money usd(String n, String day) {
    return new Money(d(n), CurrencyType.USD, date(day));
  }

  private static Money pln(String n, String day) {
    return new Money(d(n), CurrencyType.PLN, date(day));
  }

  private static Trade trade(
      String owner,
      long account,
      Wrapper wrapper,
      Side side,
      String day,
      long sequence,
      String qty,
      Money gross,
      Money fee,
      boolean confirmed) {
    return new Trade(
        owner, account, "XYZ", wrapper, side, date(day), sequence, d(qty), gross, fee, confirmed);
  }

  private static final TaxFx FX =
      (currency, day) -> day.isBefore(date("2026-01-01")) ? d("4") : d("3");

  @Test
  void convertsAcquisitionAndSaleSeparatelyAndIncludesDatedFees() {
    var buy =
        trade(
            "A",
            1,
            TAXABLE_SECURITIES,
            BUY,
            "2025-12-01",
            1,
            "10",
            usd("100", "2025-12-01"),
            usd("2", "2025-12-01"),
            true);
    var sell =
        trade(
            "A",
            1,
            TAXABLE_SECURITIES,
            SELL,
            "2026-02-01",
            2,
            "5",
            usd("80", "2026-02-01"),
            pln("4", "2026-02-01"),
            true);
    var report = optimizer.calculate("A", 2026, List.of(sell, buy), List.of(), true, FX);
    assertEquals(d("240.00"), report.proceedsPln());
    assertEquals(d("208.00"), report.costsPln());
    assertEquals(d("6.08"), report.estimatedTaxPln());
    assertEquals(d("204"), report.holdings().get(new HoldingKey(1, "XYZ")).getFirst().costPln());
  }

  @Test
  void excludesOtherOwnersWrappersAndAccounts() {
    var day = "2026-01-02";
    var trades =
        List.of(
            trade(
                "A", 1, TAXABLE_SECURITIES, BUY, day, 1, "1", pln("100", day), pln("0", day), true),
            trade("A", 2, IKE, BUY, day, 2, "1", pln("1", day), pln("0", day), true),
            trade("A", 3, IKZE, BUY, day, 3, "1", pln("1", day), pln("0", day), true),
            trade("A", 4, CRYPTO, BUY, day, 4, "1", pln("1", day), pln("0", day), true),
            trade(
                "B", 5, TAXABLE_SECURITIES, BUY, day, 5, "1", pln("1", day), pln("0", day), true));
    var result = optimizer.calculate("A", 2026, trades, List.of(), false, FX);
    assertEquals(1, result.holdings().size());
    assertFalse(result.warnings().isEmpty());
    var invalid =
        trade("A", 2, TAXABLE_SECURITIES, SELL, day, 6, "1", pln("2", day), pln("0", day), true);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            optimizer.calculate(
                "A", 2026, List.of(trades.getFirst(), invalid), List.of(), true, FX));
  }

  @Test
  void priorLossWindowAndAnnualCapAreApplied() {
    String day = "2026-01-02";
    var trades =
        List.of(
            trade(
                "A", 1, TAXABLE_SECURITIES, BUY, day, 1, "1", pln("100", day), pln("0", day), true),
            trade(
                "A",
                1,
                TAXABLE_SECURITIES,
                SELL,
                day,
                2,
                "1",
                pln("1100", day),
                pln("0", day),
                true));
    var losses =
        List.of(
            new PriorLoss(2020, d("999"), d("999"), false),
            new PriorLoss(2021, d("1000"), d("900"), true),
            new PriorLoss(2024, d("200"), d("200"), false));
    var result = optimizer.calculate("A", 2026, trades, losses, true, FX);
    assertEquals(d("700.00"), result.priorLossUsedPln());
    assertEquals(d("57.00"), result.estimatedTaxPln());
    assertEquals(2, result.remainingPriorLosses().size());
  }

  @Test
  void fifoPrefixCanCrossProfitableLotsAndPartialSaleIsMinimal() {
    String day = "2026-01-02";
    var lots = List.of(new Lot(date(day), d("2"), d("10")), new Lot(date(day), d("8"), d("160")));
    assertEquals(
        d("6"),
        optimizer
            .quantityForLoss(lots, pln("10", day), pln("0", day), d("1"), d("30"), FX)
            .orElseThrow());
    assertTrue(
        optimizer
            .quantityForLoss(lots, pln("10", day), pln("0", day), d("1"), d("100"), FX)
            .isEmpty());
  }

  @Test
  void scenariosAndYearBoundaryDoNotMutateHistory() {
    String day = "2026-12-21";
    var buy =
        trade("A", 1, TAXABLE_SECURITIES, BUY, day, 1, "2", pln("200", day), pln("0", day), true);
    var sell =
        trade(
            "A",
            1,
            TAXABLE_SECURITIES,
            SELL,
            "2026-12-31",
            2,
            "1",
            pln("50", day),
            pln("0", day),
            false);
    var scenario =
        optimizer.simulate("partial", "A", 2026, List.of(buy), List.of(sell), List.of(), true, FX);
    assertEquals(d("50.00"), scenario.after().currentYearLossPln());
    assertEquals(
        d("2"), scenario.before().holdings().get(new HoldingKey(1, "XYZ")).getFirst().quantity());
    assertFalse(scenario.after().warnings().isEmpty());
    assertEquals(
        "Settlement outside tax year.",
        AnnualTaxOptimizer.settlementWarning(2026, date("2027-01-04"), true));
    assertFalse(AnnualTaxOptimizer.settlementWarning(2026, null, false).isEmpty());
    assertEquals("", AnnualTaxOptimizer.settlementWarning(2026, date("2026-12-31"), true));
  }

  @Test
  void nbpUsesStrictlyPreviousPublishedDayAndRejectsMissingRates() {
    var rates =
        new NbpTaxRates(
            List.of(
                new Observation(CurrencyType.USD, date("2026-12-17"), d("4.1")),
                new Observation(CurrencyType.USD, date("2026-12-18"), d("4.1458"))));
    assertEquals(d("4.1"), rates.rate(CurrencyType.USD, date("2026-12-18")));
    assertEquals(d("4.1458"), rates.rate(CurrencyType.USD, date("2026-12-21")));
    assertThrows(
        IllegalArgumentException.class, () -> rates.rate(CurrencyType.EUR, date("2026-12-21")));
    assertThrows(
        IllegalArgumentException.class, () -> rates.rate(CurrencyType.USD, date("2027-01-10")));
  }

  @Test
  void settlementUsesSeparateHolidayCalendar() {
    var calendar =
        new SettlementCalendar(
            java.util.Set.of(date("2026-12-25"), date("2026-12-28")),
            java.util.Set.of(date("2026-12-25"), date("2026-12-28"), date("2027-01-01")));
    assertEquals(date("2026-12-31"), calendar.expectedSettlement(date("2026-12-29"), 2));
    assertEquals(date("2027-01-04"), calendar.expectedSettlement(date("2026-12-31"), 1));
    assertThrows(
        IllegalArgumentException.class, () -> calendar.expectedSettlement(date("2026-12-28"), 2));
  }
}
