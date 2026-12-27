package com.smartbox.investory.app.bank;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.portfolio.PortfolioContextReader;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.ui.ConcurrentModel;
import org.springframework.web.server.ResponseStatusException;

class AnnualBankReviewControllerTest {

  @Test
  void deniesUnownedReadAndImportBeforeTouchingBankData() {
    var ledger = mock(BankStatementLedger.class);
    var jdbc = mock(JdbcTemplate.class);
    var portfolios = mock(PortfolioContextReader.class);
    var fx = mock(CurrencyConversion.class);
    var planning = mock(BankReviewPlanningBridge.class);
    var approvals = mock(IncompleteBankReviewApprovals.class);
    var controller =
        new AnnualBankReviewController(
            ledger, jdbc, mock(AuthorizationService.class), portfolios, fx, planning, approvals);
    var file = new MockMultipartFile("file", new byte[0]);

    assertThatThrownBy(() -> controller.review(71, 2025, null, null, new ConcurrentModel()))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.upload(71, 2025, 33, file, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.exportNormalized(71, 2025, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.stagePlanningDraft(71, 2025, null, null, true, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    assertThatThrownBy(() -> controller.decideNormalization(71, 2025, null, true, null, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("403");
    verifyNoInteractions(ledger, jdbc, portfolios, fx, planning, approvals);
  }
}
