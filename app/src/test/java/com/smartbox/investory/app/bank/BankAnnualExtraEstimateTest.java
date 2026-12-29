package com.smartbox.investory.app.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BankAnnualExtraEstimateTest {
  private final BankAnnualExtraEstimate.Item estimate =
      new BankAnnualExtraEstimate.Item(
          2030, 12, new BigDecimal("2250"), "Synthetic annual evidence");

  @Test
  void suppressesTheWholeEstimateOnceItsSourceHasAnyCoverageInThatYear() {
    assertThat(BankAnnualExtraEstimate.observe(estimate, Map.of(7L, 365), List.of()).covered())
        .isFalse();
    assertThat(BankAnnualExtraEstimate.observe(estimate, Map.of(12L, 0), List.of()).covered())
        .isFalse();
    assertThat(BankAnnualExtraEstimate.observe(estimate, Map.of(12L, 1), List.of()).covered())
        .isTrue();
  }

  @Test
  void requiresPositiveAnnualAmountAndEvidence() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new BankAnnualExtraEstimate.Item(2030, 12, BigDecimal.ZERO, "Evidence"));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new BankAnnualExtraEstimate.Item(2030, 12, BigDecimal.ONE, " "));
  }
}
