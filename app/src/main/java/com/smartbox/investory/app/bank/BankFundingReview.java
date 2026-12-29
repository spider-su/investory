package com.smartbox.investory.app.bank;

import com.smartbox.investory.longterm.api.LongTermAssetsApi;
import com.smartbox.investory.longterm.api.model.AssetSummaryView;
import com.smartbox.investory.longterm.api.model.LongTermAssetType;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.FundingPurpose;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Report;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.SpendingBudget;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.shared.time.ApplicationTime;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Year;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class BankFundingReview {
  private final LongTermAssetsApi assets;
  private final CurrencyConversion fx;
  private final ApplicationTime time;

  BankFundingReview(LongTermAssetsApi assets, CurrencyConversion fx, ApplicationTime time) {
    this.assets = assets;
    this.fx = fx;
    this.time = time;
  }

  Summary read(
      long portfolioId,
      int year,
      CurrencyType currency,
      boolean hasHoldings,
      SpendingBudget budget,
      Report report,
      Map<EntryId, Decision> decisions,
      Map<EntryId, BankSpendingReview.Assignment> assignments) {
    var today = time.today();
    var yearEnd = Year.of(year).atMonth(12).atEndOfMonth();
    var asOf = today.isBefore(yearEnd) ? today : yearEnd;
    return new Summary(
        modeled(portfolioId, hasHoldings, budget, asOf, currency),
        booked(report, decisions, assignments, fx, currency));
  }

  private Modeled modeled(
      long portfolioId,
      boolean hasHoldings,
      SpendingBudget budget,
      LocalDate date,
      CurrencyType currency) {
    var planned =
        budget == null
            ? null
            : budget.groups().stream()
                .map(group -> group.monthlyAmount())
                .reduce(budget.otherMonthlyCosts(), BigDecimal::add)
                .multiply(BigDecimal.valueOf(12))
                .add(budget.annualExtras());
    BigDecimal gross = BigDecimal.ZERO;
    BigDecimal net = BigDecimal.ZERO;
    List<AssetSummaryView> holdings =
        hasHoldings
            ? assets.overview(portfolioId, date).groups().stream()
                .flatMap(group -> group.assets().stream())
                .filter(holding -> holding.type() == LongTermAssetType.REAL_ESTATE)
                .toList()
            : List.of();
    try {
      for (var holding : holdings) {
        var economics = holding.annualEconomics();
        if (economics == null || holding.integrityWarning()) {
          return new Modeled(
              date, null, null, planned, null, "A rental holding has unresolved model data");
        }
        gross =
            gross.add(
                fx.convertToBaseCurrency(
                    economics.grossAnnualIncome(), currency, holding.currency(), date));
        net =
            net.add(
                fx.convertToBaseCurrency(
                    economics.netAnnualIncomeAfterTax(), currency, holding.currency(), date));
      }
      return new Modeled(
          date, gross, net, planned, planned == null ? null : planned.subtract(net), null);
    } catch (CurrencyConversionUnavailableException e) {
      return new Modeled(date, null, null, planned, null, e.getMessage());
    }
  }

  static Booked booked(
      Report report,
      Map<EntryId, Decision> decisions,
      Map<EntryId, BankSpendingReview.Assignment> assignments,
      CurrencyConversion fx,
      CurrencyType currency) {
    if (report.bookings().isEmpty()) {
      return new Booked(null, null, null, Map.of(), null, 0, "No imported bookings for this year");
    }
    BigDecimal rent = BigDecimal.ZERO;
    BigDecimal rentalCosts = BigDecimal.ZERO;
    BigDecimal household = BigDecimal.ZERO;
    var funding = new EnumMap<FundingPurpose, BigDecimal>(FundingPurpose.class);
    int unknownHouseholdEntries = 0;
    try {
      for (var booking : report.bookings()) {
        var entry = booking.entry();
        if (booking.kind() == Kind.RENTAL_RECEIPT) {
          rent = rent.add(BankReviewEvidence.convert(entry, currency, fx));
        } else if (booking.kind() == Kind.RENTAL_COST || booking.kind() == Kind.RENTAL_REFUND) {
          rentalCosts = rentalCosts.subtract(BankReviewEvidence.convert(entry, currency, fx));
        } else if (booking.kind() == Kind.BUSINESS_FUNDING) {
          funding.merge(
              decisions.get(entry.id()).fundingPurpose(),
              BankReviewEvidence.convert(entry, currency, fx),
              BigDecimal::add);
        } else if (!booking.kind().estimated()) {
          var amounts = report.spendingAmounts(booking);
          Map<EntryId, BigDecimal> converted = null;
          for (var original : amounts.keySet()) {
            var assignment = assignments.get(original);
            if (assignment == null || !assignment.complete()) {
              unknownHouseholdEntries++;
            } else if (assignment.treatment() != BankSpendingReview.Treatment.OUTSIDE_BUDGET) {
              if (converted == null) {
                converted =
                    BankReviewEvidence.convertPortions(
                        entry, amounts, part -> BankReviewEvidence.convert(part, currency, fx));
              }
              household = household.subtract(converted.get(original));
            }
          }
        }
      }
      BigDecimal householdFunding =
          funding
              .getOrDefault(FundingPurpose.RECURRING, BigDecimal.ZERO)
              .add(funding.getOrDefault(FundingPurpose.ANNUAL_EXTRA, BigDecimal.ZERO));
      return new Booked(
          rent,
          rentalCosts,
          household,
          Map.copyOf(funding),
          rent.subtract(rentalCosts).add(householdFunding).subtract(household),
          unknownHouseholdEntries,
          null);
    } catch (CurrencyConversionUnavailableException e) {
      return new Booked(null, null, null, Map.of(), null, unknownHouseholdEntries, e.getMessage());
    }
  }

  public record Summary(Modeled modeled, Booked booked) {}

  public record Modeled(
      LocalDate asOf,
      BigDecimal rentalGross,
      BigDecimal rentalNet,
      BigDecimal householdPlan,
      BigDecimal planGap,
      String unavailable) {}

  public record Booked(
      BigDecimal rentalReceipts,
      BigDecimal rentalCosts,
      BigDecimal householdSpending,
      Map<FundingPurpose, BigDecimal> proxies,
      BigDecimal knownFundingBalance,
      int unassigned,
      String unavailable) {
    public BigDecimal proxy(FundingPurpose purpose) {
      return proxies.getOrDefault(purpose, BigDecimal.ZERO);
    }
  }
}
