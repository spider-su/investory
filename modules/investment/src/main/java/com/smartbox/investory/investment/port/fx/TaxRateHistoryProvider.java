package com.smartbox.investory.investment.port.fx;

import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Published NBP Table A PLN rates, not broker execution or synthetic cross rates. */
public interface TaxRateHistoryProvider {
  record Observation(CurrencyType currency, LocalDate published, BigDecimal plnPerUnit) {}

  List<Observation> fetchPlnRates(LocalDate from, LocalDate to);
}
