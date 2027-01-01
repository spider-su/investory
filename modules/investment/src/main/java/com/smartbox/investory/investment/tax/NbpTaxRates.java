package com.smartbox.investory.investment.tax;

import com.smartbox.investory.investment.port.fx.TaxRateHistoryProvider;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.NavigableMap;
import java.util.TreeMap;

/** Strict prior-publication lookup. Never substitutes valuation FX or a future rate. */
public final class NbpTaxRates implements AnnualTaxOptimizer.TaxFx {
  private final EnumMap<CurrencyType, NavigableMap<LocalDate, BigDecimal>> rates =
      new EnumMap<>(CurrencyType.class);

  public NbpTaxRates(Iterable<TaxRateHistoryProvider.Observation> observations) {
    for (var row : observations) {
      if (row.published() == null || row.plnPerUnit() == null || row.plnPerUnit().signum() <= 0)
        throw new IllegalArgumentException("Invalid NBP observation");
      var previous =
          rates
              .computeIfAbsent(row.currency(), ignored -> new TreeMap<>())
              .putIfAbsent(row.published(), row.plnPerUnit());
      if (previous != null && previous.compareTo(row.plnPerUnit()) != 0)
        throw new IllegalArgumentException("Conflicting NBP observations");
    }
  }

  @Override
  public BigDecimal rate(CurrencyType currency, LocalDate date) {
    if (currency == CurrencyType.PLN) return BigDecimal.ONE;
    var series = rates.get(currency);
    var entry = series == null ? null : series.lowerEntry(date);
    if (entry == null || entry.getKey().isBefore(date.minusDays(10)))
      throw new IllegalArgumentException("Missing prior NBP rate for " + currency + " on " + date);
    return entry.getValue();
  }
}
