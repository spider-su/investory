package com.smartbox.investory.ui.retirement.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.smartbox.investory.profile.api.model.InvestmentProfile;
import com.smartbox.investory.profile.api.model.ProfileIncomeSummary;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.retirement.api.RetirementPresentationApi;
import com.smartbox.investory.retirement.api.model.AnnualCostView;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.ui.profile.ProfileClient;
import com.smartbox.investory.ui.profile.RetirementProfileClient;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FinancialLandscapePageAssemblerTest {
  private final ProfileClient profiles = mock(ProfileClient.class);
  private final RetirementProfileClient retirementProfile = mock(RetirementProfileClient.class);
  private final AnnualCostsClient annualCosts = mock(AnnualCostsClient.class);
  private final RetirementPresentationApi presentation = mock(RetirementPresentationApi.class);
  private final FinancialLandscapePageAssembler assembler =
      new FinancialLandscapePageAssembler(profiles, retirementProfile, annualCosts, presentation);

  @BeforeEach
  void setup() {
    when(presentation.toDisplay(any(BigDecimal.class), eq(CurrencyType.PLN)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    InvestmentProfile profile = mock(InvestmentProfile.class);
    when(profile.portfolioId()).thenReturn(7L);
    when(profile.currency()).thenReturn(CurrencyType.PLN);
    ProfileIncomeSummary summary = mock(ProfileIncomeSummary.class);
    when(summary.combinedNetAnnualIncome()).thenReturn(new BigDecimal("252300"));
    when(summary.marketNetAnnualIncome()).thenReturn(new BigDecimal("62300"));
    when(summary.longTermAnnualIncome()).thenReturn(new BigDecimal("190000"));
    when(summary.investmentIncomeBase()).thenReturn(new BigDecimal("583000"));
    when(profile.marketPortfolioValue()).thenReturn(new BigDecimal("794120"));
    when(profile.incomeSummary()).thenReturn(summary);
    when(profile.liquidAssets()).thenReturn(new BigDecimal("120000"));
    when(profile.illiquidAssets()).thenReturn(new BigDecimal("6250000"));
    when(profile.longTermInvestmentValue()).thenReturn(new BigDecimal("4360000"));
    when(profiles.loadProfile(7L)).thenReturn(profile);
    when(retirementProfile.currentYearAnnualCost(7L, CurrencyType.PLN))
        .thenReturn(
            new AnnualCostView(true, new BigDecimal("255800"), CurrencyType.PLN, 2026, 11L));
  }

  @Test
  void displaysAllExpenseGroupsInTheSameCurrencyAsTheAnnualCost() {
    var profile = profiles.loadProfile(7L);
    when(profile.currency()).thenReturn(CurrencyType.USD);
    when(retirementProfile.currentYearAnnualCost(7L, CurrencyType.USD))
        .thenReturn(new AnnualCostView(true, new BigDecimal("1500"), CurrencyType.USD, 2026, 11L));
    when(annualCosts.load(7L, 11L, 2026))
        .thenReturn(
            new RetirementAnnualCostsApi.AnnualCosts(
                11L,
                2026,
                "Plan",
                List.of(
                    new RetirementAnnualCostsApi.Group(
                        1L, "Housing", new BigDecimal("300"), 0, 1L, "Housing")),
                new BigDecimal("400"),
                new BigDecimal("4800"),
                new BigDecimal("1200"),
                null,
                null,
                new BigDecimal("100")));
    when(presentation.toDisplay(any(BigDecimal.class), eq(CurrencyType.USD)))
        .thenAnswer(
            invocation -> invocation.<BigDecimal>getArgument(0).divide(BigDecimal.valueOf(4)));

    var page = assembler.assemble(7L);
    assertThat(page.annualExpenses()).isEqualByComparingTo("1500");
    assertThat(page.expenseGroups())
        .extracting(FinancialLandscapePageView.ExpenseGroupView::monthlyAmount)
        .satisfiesExactly(
            value -> assertThat(value).isEqualByComparingTo("75"),
            value -> assertThat(value).isEqualByComparingTo("25"),
            value -> assertThat(value).isEqualByComparingTo("25"));
  }

  @Test
  void usesProfileIncomeAndCurrentYearCostsForEveryTotal() {
    when(annualCosts.load(7L, 11L, 2026))
        .thenReturn(
            new RetirementAnnualCostsApi.AnnualCosts(
                11L,
                2026,
                "Plan",
                List.of(
                    new RetirementAnnualCostsApi.Group(
                        1L, "Housing", new BigDecimal("6000"), 0, 1L, "Housing")),
                new BigDecimal("6000"),
                new BigDecimal("72000"),
                BigDecimal.ZERO,
                null,
                null,
                BigDecimal.ZERO));

    var page = assembler.assemble(7L);

    assertThat(page.portfolioId()).isEqualTo(7L);
    assertThat(page.currency()).isEqualTo("PLN");
    assertThat(page.year()).isEqualTo(2026);
    assertThat(page.annualIncome()).isEqualByComparingTo("252300");
    assertThat(page.annualCashIncome()).isEqualByComparingTo("190000");
    assertThat(page.annualMarketResult()).isEqualByComparingTo("62300");
    assertThat(page.annualExpenses()).isEqualByComparingTo("255800");
    assertThat(page.annualGap()).isEqualByComparingTo("3500");
    assertThat(page.liquidAssets()).isEqualByComparingTo("120000");
    assertThat(page.illiquidAssets()).isEqualByComparingTo("6250000");
    assertThat(page.longTermInvestmentValue()).isEqualByComparingTo("4360000");
    assertThat(page.asAttributes(false))
        .containsEntry("longTermInvestmentValue", new BigDecimal("4360000"));
    assertThat(page.marketIncomeBase()).isEqualByComparingTo("583000");
    assertThat(page.expenseGroups()).hasSize(1);
    assertThat(page.annualCashIncome().add(page.annualMarketResult()))
        .isEqualByComparingTo(page.annualIncome());
    verify(profiles).loadProfile(7L);
    verify(retirementProfile).currentYearAnnualCost(7L, CurrencyType.PLN);
    verify(annualCosts).load(7L, 11L, 2026);
  }

  @Test
  void marketWindUsesProfileFallbackBaseWhenIncomeBaseUnavailable() {
    var profile = profiles.loadProfile(7L);
    when(profile.incomeSummary().investmentIncomeBase()).thenReturn(null);
    var cost = new AnnualCostView(true, new BigDecimal("252000"), CurrencyType.PLN, 2026, null);
    when(retirementProfile.currentYearAnnualCost(7L, CurrencyType.PLN)).thenReturn(cost);

    assertThat(assembler.assemble(7L).marketIncomeBase()).isEqualByComparingTo("794120");
    assertThat(assembler.assembleCompactAttributes(profile, cost))
        .doesNotContainKey("marketIncomeBase");
  }

  @Test
  void compactReusesProfileFactsAndLoadsSharedSpendingGroups() {
    when(annualCosts.load(7L, 11L, 2026))
        .thenReturn(
            new RetirementAnnualCostsApi.AnnualCosts(
                11L,
                2026,
                "Plan",
                List.of(
                    new RetirementAnnualCostsApi.Group(
                        1L, "School", new BigDecimal("4750"), 0, 1L, "School")),
                new BigDecimal("4750"),
                new BigDecimal("57000"),
                new BigDecimal("60000"),
                null,
                null,
                BigDecimal.ZERO));
    var profile = profiles.loadProfile(7L);
    clearInvocations(profiles, retirementProfile);

    var attributes =
        assembler.assembleCompactAttributes(
            profile,
            new AnnualCostView(true, new BigDecimal("255800"), CurrencyType.PLN, 2026, 11L));

    assertThat(attributes).containsEntry("annualIncome", new BigDecimal("252300"));
    assertThat(attributes).containsEntry("annualExpenses", new BigDecimal("255800"));
    assertThat(attributes)
        .containsEntry(
            "expenseGroups",
            List.of(
                new FinancialLandscapePageView.ExpenseGroupView("School", new BigDecimal("4750")),
                new FinancialLandscapePageView.ExpenseGroupView(
                    "Annual extras", new BigDecimal("5000.00000000"))));
    assertThat(attributes)
        .doesNotContainKeys("liquidAssets", "illiquidAssets", "longTermInvestmentValue");
    verify(annualCosts).load(7L, 11L, 2026);
    verifyNoInteractions(profiles, retirementProfile);
  }

  @Test
  void keepsProfileIncomeButNoBalanceWhenPlanCostsUnavailable() {
    when(retirementProfile.currentYearAnnualCost(7L, CurrencyType.PLN))
        .thenReturn(AnnualCostView.unavailable(CurrencyType.PLN, 2026));

    var page = assembler.assemble(7L);

    assertThat(page.year()).isEqualTo(2026);
    assertThat(page.annualIncome()).isEqualByComparingTo("252300");
    assertThat(page.annualCashIncome()).isEqualByComparingTo("190000");
    assertThat(page.annualExpenses()).isNull();
    assertThat(page.annualGap()).isNull();
    assertThat(page.expenseGroups()).isEmpty();
    verifyNoInteractions(annualCosts);
  }

  @Test
  void derivesPositiveSurplusFromSameProfileTotals() {
    when(retirementProfile.currentYearAnnualCost(7L, CurrencyType.PLN))
        .thenReturn(
            new AnnualCostView(true, new BigDecimal("180000"), CurrencyType.PLN, 2026, null));

    var page = assembler.assemble(7L);

    assertThat(page.annualExpenses()).isEqualByComparingTo("180000");
    assertThat(page.annualGap()).isEqualByComparingTo("0");
    verifyNoInteractions(annualCosts);
  }
}
