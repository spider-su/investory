package com.smartbox.investory.app.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.integrations.bank.BankStatementLedger.LedgerTransaction;
import com.smartbox.investory.integrations.bank.ExternalBankTransaction;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.retirement.api.RetirementPresentationApi;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.testsupport.FastDatabase;
import com.smartbox.investory.testsupport.WorkerDatabase;
import com.smartbox.investory.ui.retirement.simulation.SpendingComparisonReader.Period;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = "app.security.csrf-protection-required=true")
@AutoConfigureMockMvc
@ActiveProfiles("test-fast")
class AnnualBankReviewHistoricalFxIT {
  private static final WorkerDatabase DATABASE =
      FastDatabase.scopedDatabase("annual_bank_review_historical_fx");

  @DynamicPropertySource
  static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", DATABASE::jdbcUrl);
    registry.add("spring.datasource.username", DATABASE::username);
    registry.add("spring.datasource.password", DATABASE::password);
  }

  @AfterAll
  static void closeDatabase() {
    DATABASE.close();
  }

  @Autowired private BankStatementLedger ledger;
  @Autowired private MockMvc mvc;
  @Autowired private JdbcTemplate jdbc;

  @Test
  void keepsYearEndTransferUnclassifiedWhenItsJanuaryCreditHasTwoMatches() {
    var dec31 = LocalDate.of(2026, 12, 31);
    var rows =
        List.of(
            transfer(1, "sender", "recipient", dec31, "-25"),
            transfer(2, "recipient", "sender", dec31.plusDays(3), "25"),
            transfer(3, "sender", "recipient", dec31.plusDays(6), "-25"));
    var source = mock(BankStatementLedger.class);
    when(source.transactions(eq(1L), any(), any()))
        .thenAnswer(
            invocation -> {
              LocalDate through = invocation.getArgument(2);
              return rows.stream()
                  .filter(row -> !row.transaction().bookingDate().isAfter(through))
                  .toList();
            });
    var costs = mock(RetirementAnnualCostsApi.class);
    when(costs.findSpendingBudget(1L, 77L, 2026))
        .thenReturn(
            Optional.of(
                new RetirementAnnualCostsApi.SpendingBudget(
                    "Synthetic", List.of(), BigDecimal.ZERO, BigDecimal.ZERO)));
    var presentation = mock(RetirementPresentationApi.class);
    when(presentation.toDisplay(BigDecimal.ZERO, CurrencyType.PLN)).thenReturn(BigDecimal.ZERO);
    var comparison =
        new AnnualCostsSpendingComparison(
                source, jdbc, costs, (amount, target, from, date) -> amount, presentation)
            .load(1, 77, CurrencyType.PLN, new Period(dec31.withDayOfYear(1), dec31, 12, true))
            .orElseThrow();
    assertThat(comparison.unclassifiedCount()).isEqualTo(1);
    assertThat(comparison.unclassifiedOutflow()).isEqualByComparingTo("25");
  }

  private static LedgerTransaction transfer(
      int row, String from, String to, LocalDate date, String amount) {
    return new LedgerTransaction(
        9000L,
        row,
        1L,
        new ExternalBankTransaction(
            null,
            from,
            null,
            date,
            date,
            null,
            new BigDecimal(amount),
            "PLN",
            null,
            to,
            null,
            null,
            null),
        null,
        to,
        null);
  }

  @Test
  void rendersHistoricalPlnBookingsWhenUsdEquivalentIsUnavailable() throws Exception {
    long portfolio = 1L; // Snapshot portfolio with USD base currency.
    long account = ledger.registerAccount(portfolio, "00000000000000000000000000", "PLN");
    String statement =
        """
        #Za okres:
        2024-01-01;2024-01-31
        #Na rachunku:
        PL00 0000 0000 0000 0000 0000 0000
        #Waluta;PLN
        #Saldo pocz\u0105tkowe;50,00
        #Data operacji;#Data ksi\u0119gowania;#Opis operacji;#Kwota;#Saldo po operacji;#Numer konta;#Tytu\u0142;#Nadawca/Odbiorca
        2024-01-02;2024-01-03;Purchase;-5,00;45,00;00000000000000000000000001;Historical purchase;Synthetic Store
        #Liczba operacji;1
        #Suma uzna\u0144;0,00
        #Suma obci\u0105\u017ce\u0144;-5,00
        #Saldo ko\u0144cowe;45,00
        """;
    ledger.importStatement(portfolio, account, statement.getBytes(Charset.forName("windows-1250")));

    mvc.perform(
            get("/portfolios/{id}/annual-bank-review/2024", portfolio)
                .with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Historical purchase")))
        .andExpect(content().string(containsString("Export totals CSV")))
        .andExpect(content().string(containsString("Export normalized CSV")))
        .andExpect(
            content()
                .string(
                    containsString(
                        "Portfolio currency equivalent unavailable: FX rate unavailable: "
                            + "source=PLN, target=USD, valuationDate=2024-01-03, status=MISSING_RATE")));

    mvc.perform(
            get("/portfolios/{id}/annual-bank-review/2024/totals.csv", portfolio)
                .with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("net_booked_cash")))
        .andExpect(content().string(containsString("2024,PLN,-5.00,")));
    mvc.perform(
            get("/portfolios/{id}/annual-bank-review/2024/normalized.csv", portfolio)
                .with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("net_reviewed_cash")))
        .andExpect(content().string(matchesPattern("(?s).*\\r\\n2024,PLN,-5\\.0+,.*")));

    mvc.perform(
            post("/portfolios/{id}/annual-bank-review/2024/review", portfolio)
                .with(user("admin").roles("ADMIN"))
                .param("classification", "SPENDING")
                .param("selected", "1:1"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/portfolios/{id}/annual-bank-review/2024/spending-rules/retrospective", portfolio)
                .with(user("admin").roles("ADMIN"))
                .param("categoryId", "1")
                .param("treatment", "RECURRING"))
        .andExpect(status().isForbidden());
  }
}
