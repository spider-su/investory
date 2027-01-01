package com.smartbox.investory.longterm.api;

import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public interface BondReinvestments {
  record Source(
      Long id,
      String name,
      CurrencyType currency,
      BigDecimal value,
      BigDecimal interestRate,
      LocalDate maturityDate,
      boolean mature,
      Draft draft) {}

  record Draft(BigDecimal value, BigDecimal interestRate, LocalDate maturityDate) {}

  List<Source> sources(Long portfolioId);

  void save(Long portfolioId, Long bondId, BigDecimal value, BigDecimal rate, LocalDate maturity);

  void confirm(Long portfolioId, Long bondId);
}
