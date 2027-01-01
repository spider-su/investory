package com.smartbox.investory.retirement.simulation;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;

class ReinvestmentCapitalTest {
  @Test
  void proRataWithdrawalAndCashFundedHandoffConservePrincipal() {
    var values = new LinkedHashMap<Long, BigDecimal>();
    values.put(1L, new BigDecimal("100"));
    values.put(2L, new BigDecimal("300"));
    var remaining = ReinvestmentCapital.withdrawProRata(values, new BigDecimal("80"));
    assertEquals(0, remaining.get(1L).compareTo(new BigDecimal("80")));
    assertEquals(0, remaining.get(2L).compareTo(new BigDecimal("240")));
    var result =
        ReinvestmentCapital.handoff(remaining.get(1L), new BigDecimal("120"), new BigDecimal("30"));
    assertEquals(0, result.reinvested().compareTo(new BigDecimal("110")));
    assertEquals(0, result.cashEnd().signum());
    assertEquals(0, result.unfunded().compareTo(new BigDecimal("10")));
  }
}
