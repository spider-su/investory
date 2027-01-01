package com.smartbox.investory.investment.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smartbox.investory.investment.infrastructure.persistence.benchmark.BenchmarkMonthlyCloseEntity;
import com.smartbox.investory.investment.infrastructure.persistence.benchmark.BenchmarkMonthlyCloseRepository;
import com.smartbox.investory.investment.port.market.MarketDataProvider;
import com.smartbox.investory.shared.time.ClockApplicationTime;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class BenchmarkMarketDataServiceTest {
  private final BenchmarkMonthlyCloseRepository repository = org.mockito.Mockito.mock();
  private final MarketDataProvider marketDataProvider = org.mockito.Mockito.mock();
  private final ClockApplicationTime time =
      new ClockApplicationTime(
          Clock.fixed(Instant.parse("2026-10-01T20:00:00Z"), ZoneOffset.UTC),
          ZoneId.of("Europe/Warsaw"));

  @Test
  void currentQuoteIsCachedWithoutChangingItsObservationDate() {
    var quote =
        new MarketDataProvider.LatestQuote(
            "SPY", "USD", java.time.LocalDate.of(2026, 9, 30), 700.0);
    when(marketDataProvider.fetchLatestQuote("SPY")).thenReturn(java.util.Optional.of(quote));
    var service = new BenchmarkMarketDataService(repository, marketDataProvider, time);
    assertThat(service.currentQuote()).contains(quote);
    assertThat(service.currentQuote()).contains(quote);
    verify(marketDataProvider, times(1)).fetchLatestQuote("SPY");
  }

  @Test
  void annualPriceReturnsRequireBothDecemberClosesAndExcludeCurrentYear() {
    when(repository.findBySymbolOrderByMonthDateAsc("SPY"))
        .thenReturn(
            List.of(
                close(2024, "100"), close(2025, "110"), close(2026, "121"), close(2027, "130")));
    var service = new BenchmarkMarketDataService(repository, marketDataProvider, time);

    var returns = service.completedAnnualPriceReturns(2027);

    assertThat(returns).containsOnlyKeys(2025, 2026);
    assertThat(returns.get(2025)).isEqualByComparingTo("0.10");
    assertThat(returns.get(2026)).isEqualByComparingTo("0.10");
  }

  private static BenchmarkMonthlyCloseEntity close(int year, String price) {
    return BenchmarkMonthlyCloseEntity.builder()
        .symbol("SPY")
        .monthDate(java.time.LocalDate.of(year, 12, 1))
        .closePrice(new BigDecimal(price))
        .build();
  }

  @Test
  void marketPriceRefreshPersistsCurrentMonthBenchmarkCloseOncePerDay() {
    TreeMap<String, Double> fetched = new TreeMap<>();
    fetched.put("2026-10", 701.25);
    when(marketDataProvider.fetchMonthlyCloses("SPY", 120)).thenReturn(fetched);
    when(repository.findBySymbolOrderByMonthDateAsc("SPY")).thenReturn(List.of());
    BenchmarkMarketDataService service =
        new BenchmarkMarketDataService(repository, marketDataProvider, time);

    service.refreshMonthlyCloses();
    service.refreshMonthlyCloses();

    ArgumentCaptor<List<BenchmarkMonthlyCloseEntity>> rows = ArgumentCaptor.forClass(List.class);
    verify(repository).saveAll(rows.capture());
    assertThat(rows.getValue())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getSymbol()).isEqualTo("SPY");
              assertThat(row.getMonthDate()).isEqualTo(java.time.LocalDate.of(2026, 10, 1));
              assertThat(row.getClosePrice()).isEqualByComparingTo(new BigDecimal("701.25"));
            });
    verify(marketDataProvider, times(1)).fetchMonthlyCloses("SPY", 120);
  }
}
