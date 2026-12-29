package com.smartbox.investory.retirement.api.model;

import java.math.BigDecimal;

/** Calendar-year overrides; a null component keeps the scenario's existing assumption. */
public record AnnualSpendingBudget(BigDecimal recurring, BigDecimal extras) {
  public AnnualSpendingBudget {
    if ((recurring != null && recurring.signum() < 0) || (extras != null && extras.signum() < 0))
      throw new IllegalArgumentException("Annual spending must be zero or greater");
  }
}
