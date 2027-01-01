package com.smartbox.investory.retirement.simulation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;

/** Allocation primitives for planned bond reinvestments. */
final class ReinvestmentCapital {
  private ReinvestmentCapital() {}

  static Map<Long, BigDecimal> withdrawProRata(
      Map<Long, BigDecimal> balances, BigDecimal withdrawal) {
    BigDecimal total = balances.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    if (withdrawal.signum() < 0 || withdrawal.compareTo(total) > 0) {
      throw new IllegalArgumentException("Withdrawal exceeds active bond principal");
    }
    Map<Long, BigDecimal> result = new LinkedHashMap<>();
    BigDecimal remaining = withdrawal;
    BigDecimal remainingTotal = total;
    for (var entry : balances.entrySet()) {
      BigDecimal value = entry.getValue();
      if (value.signum() < 0) throw new IllegalArgumentException("Negative bond principal");
      BigDecimal share =
          remainingTotal.signum() == 0
              ? BigDecimal.ZERO
              : remaining
                  .multiply(value)
                  .divide(remainingTotal, 12, RoundingMode.HALF_UP)
                  .min(value)
                  .min(remaining);
      result.put(entry.getKey(), value.subtract(share));
      remaining = remaining.subtract(share);
      remainingTotal = remainingTotal.subtract(value);
    }
    return result;
  }

  static Handoff handoff(BigDecimal remainingPrincipal, BigDecimal requested, BigDecimal cash) {
    if (remainingPrincipal.signum() < 0 || requested.signum() < 0 || cash.signum() < 0)
      throw new IllegalArgumentException("Negative value");
    BigDecimal funded = requested.min(remainingPrincipal.add(cash));
    BigDecimal cashUsed = funded.subtract(remainingPrincipal).max(BigDecimal.ZERO);
    BigDecimal cashReturned = remainingPrincipal.subtract(funded).max(BigDecimal.ZERO);
    return new Handoff(
        funded, cash.subtract(cashUsed).add(cashReturned), requested.subtract(funded));
  }

  record Handoff(BigDecimal reinvested, BigDecimal cashEnd, BigDecimal unfunded) {}
}
