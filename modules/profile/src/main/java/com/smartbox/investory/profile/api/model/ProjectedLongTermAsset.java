package com.smartbox.investory.profile.api.model;

import com.smartbox.investory.longterm.api.model.CashFlowType;
import com.smartbox.investory.longterm.api.model.RentalContractProjectionModel;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.shared.util.CollectionUtils;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Long-Term facts frozen in the {@link InvestmentProfile} reporting currency. */
public record ProjectedLongTermAsset(
    Long id,
    String name,
    EconomicBucket bucket,
    CurrencyType currency,
    BigDecimal currentValue,
    Liquidity liquidity,
    List<Period> periods,
    List<RentalContractProjectionModel> rentalContracts,
    LocalDate maturityDate,
    com.smartbox.investory.longterm.api.model.LongTermAssetProjectionModel.Reinvestment
        reinvestment) {
  public ProjectedLongTermAsset {
    periods = CollectionUtils.immutableListOrEmpty(periods);
    rentalContracts = CollectionUtils.immutableListOrEmpty(rentalContracts);
  }

  public record Period(
      LocalDate validFrom,
      LocalDate validTo,
      BigDecimal annualIncome,
      BigDecimal annualExpense,
      BigDecimal annualReturnRate,
      CashFlowType cashFlowType,
      boolean paidByTenant) {}

  /** Preserve coupon yield, not the original cash amount, when principal changes. */
  public ProjectedLongTermAsset withCurrentValue(BigDecimal value) {
    var rebased = periods;
    if (bucket == EconomicBucket.FIXED_INCOME
        && currentValue != null
        && currentValue.signum() > 0) {
      rebased =
          periods.stream()
              .map(
                  p ->
                      p.annualIncome() == null
                          ? p
                          : new Period(
                              p.validFrom(),
                              p.validTo(),
                              p.annualIncome()
                                  .multiply(value)
                                  .divide(currentValue, 12, java.math.RoundingMode.HALF_UP),
                              p.annualExpense(),
                              p.annualReturnRate(),
                              p.cashFlowType(),
                              p.paidByTenant()))
              .toList();
    }
    return new ProjectedLongTermAsset(
        id,
        name,
        bucket,
        currency,
        value,
        liquidity,
        rebased,
        rentalContracts,
        maturityDate,
        reinvestment);
  }
}
