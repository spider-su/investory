package com.smartbox.investory.app.bank;

import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.REVIEW;
import static com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind.SPENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.smartbox.investory.app.bank.AnnualBankReviewController.ReviewFilter;
import com.smartbox.investory.app.bank.AnnualBankReviewController.ReviewRow;
import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.ClassifiedBooking;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.portfolio.PortfolioContextReader;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.ui.ConcurrentModel;
import org.springframework.web.server.ResponseStatusException;

class AnnualBankReviewControllerTest {

  @Test
  void stagingDoesNotRequestFxForEntirelyOutsideBudgetBookings() {
    var date = LocalDate.of(2025, 1, 3);
    var household =
        new Entry(new EntryId(1L, 1), "local", null, date, "PLN", new BigDecimal("-25"));
    var outside =
        new Entry(new EntryId(2L, 1), "foreign", null, date, "EUR", new BigDecimal("-42"));
    var report =
        new AnnualBankCashFlows.Report(
            Map.of(),
            List.of(),
            List.of(
                new ClassifiedBooking(household, SPENDING),
                new ClassifiedBooking(outside, SPENDING)),
            Map.of());
    assertThat(
            AnnualBankReviewController.planningSpending(
                report,
                Map.of(
                    outside.id(),
                    new BankSpendingReview.Assignment(
                        null, BankSpendingReview.Treatment.OUTSIDE_BUDGET, null)),
                entry -> {
                  assertThat(entry.currency()).isEqualTo("PLN");
                  return entry.amount();
                }))
        .isEqualByComparingTo("25");
  }

  @Test
  void normalizedDrilldownOmitsExcludedEvidenceWithoutChangingFactualReview() {
    var date = LocalDate.of(2025, 1, 3);
    var row =
        new ReviewRow(
            "1:1",
            33,
            date,
            "Purchase",
            null,
            "Shop",
            null,
            null,
            "-5",
            "PLN",
            SPENDING,
            null,
            new IncompleteBankReviewApprovals.NormalizationExclusion(
                new EntryId(1L, 1), "Cancelled purchase"));
    var normalized =
        new ReviewFilter(
            date, date, null, null, null, null, null, null, null, null, null, null, null, null,
            true, null);
    assertThat(normalized.matchesDetails(row)).isFalse();
    assertThat(new ReviewFilter(date, date, null, null, null, null, null).matchesDetails(row))
        .isTrue();
  }

  @Test
  void unresolvedScopeOverridesConflictingClassificationButKeepsOtherFilters() {
    var date = LocalDate.of(2025, 1, 3);
    var unresolved = new ReviewFilter(date, date, 33L, SPENDING, "shop", "purchase", true);
    var matching =
        new ReviewRow(
            "1:1", 33, date, "Purchase", null, "Shop", null, null, "-5", "PLN", REVIEW, null, null);
    var differentAccount =
        new ReviewRow(
            "1:2", 34, date, "Purchase", null, "Shop", null, null, "-5", "PLN", REVIEW, null, null);
    var classified =
        new ReviewRow(
            "1:3",
            33,
            date,
            "Purchase",
            null,
            "Shop",
            null,
            null,
            "-5",
            "PLN",
            SPENDING,
            null,
            null);

    assertThat(List.of(matching, differentAccount, classified))
        .filteredOn(unresolved::matchesDetails)
        .filteredOn(unresolved::matchesClassification)
        .containsExactly(matching);
  }

  @Test
  void deniesUnownedReadAndImportBeforeTouchingBankData() {
    var ledger = mock(BankStatementLedger.class);
    var jdbc = mock(JdbcTemplate.class);
    var portfolios = mock(PortfolioContextReader.class);
    var fx = mock(CurrencyConversion.class);
    var planning = mock(BankReviewPlanningBridge.class);
    var approvals = mock(IncompleteBankReviewApprovals.class);
    var annualCosts = mock(RetirementAnnualCostsApi.class);
    var controller =
        new AnnualBankReviewController(
            ledger,
            jdbc,
            mock(AuthorizationService.class),
            portfolios,
            fx,
            planning,
            approvals,
            annualCosts,
            mock(BankFundingReview.class));
    var file = new MockMultipartFile("file", new byte[0]);

    assertThatThrownBy(
            () ->
                controller.review(
                    71, 2025, null, 3L, null, null, false, 1, null, new ConcurrentModel()))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.upload(71, 2025, 33, file, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(
            () -> controller.searchAdjustmentOriginals(71, 2025, "1:2", "shop", null, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(
            () -> controller.retrospectiveRule(71, 2025, null, null, false, null, null, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(
            () ->
                controller.saveReview(
                    71,
                    2025,
                    List.of("1:2"),
                    "SPENDING",
                    null,
                    null,
                    null,
                    null,
                    true,
                    1L,
                    BankSpendingReview.Treatment.RECURRING,
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.exportNormalized(71, 2025, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.stagePlanningDraft(71, 2025, null, null, true, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.decideNormalization(71, 2025, null, true, null, null, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.assignSpending(71, 2025, null, null, null, null, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.createSpendingRule(71, 2025, null, null, null, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    verifyNoInteractions(ledger, jdbc, portfolios, fx, planning, approvals, annualCosts);
  }
}
