package com.smartbox.investory.app.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.smartbox.investory.app.bank.BankBaselineManifest.Booking;
import com.smartbox.investory.app.bank.BankBaselineManifest.Compensation;
import com.smartbox.investory.app.bank.BankBaselineManifest.Manifest;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.integrations.bank.BankStatementLedger.AccountRole;
import com.smartbox.investory.integrations.bank.BankStatementLedger.LedgerTransaction;
import com.smartbox.investory.integrations.bank.ExternalBankTransaction;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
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
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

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
  @Autowired private ObjectMapper json;

  @Test
  void staleImportPreviewDoesNotWriteAfterAnOverlappingImport() throws Exception {
    long account = ledger.registerAccount(1, "00000000000000000000000007", "PLN");
    var january =
        """
        #Za okres;2077-01-01;2077-01-31
        #Na rachunku;00000000000000000000000007
        #Waluta;PLN
        #Saldo pocz\u0105tkowe;50,00
        #Data operacji;#Data ksi\u0119gowania;#Opis operacji;#Kwota;#Saldo po operacji
        2077-01-03;2077-01-03;Preview race fixture;-5,00;45,00
        #Liczba operacji;1
        #Suma uzna\u0144;0,00
        #Suma obci\u0105\u017ce\u0144;-5,00
        #Saldo ko\u0144cowe;45,00
        """;
    var cp1250 = Charset.forName("windows-1250");
    var extension = january.replace("2077-01-31", "2077-02-02").getBytes(cp1250);
    var file = new MockMultipartFile("file", "preview-race.csv", "text/csv", extension);
    var url = "/portfolios/1/annual-bank-review/2077/statements";
    var response =
        mvc.perform(
                multipart(url + "/preview")
                    .file(file)
                    .with(user("admin").roles("ADMIN"))
                    .with(csrf()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.newBookings").value(1))
            .andReturn()
            .getResponse();
    var revision = json.readTree(response.getContentAsString()).path("revision").asText();
    mvc.perform(multipart(url).file(file).with(user("admin").roles("ADMIN")).with(csrf()))
        .andExpect(status().isBadRequest());
    ledger.importStatement(1, account, january.getBytes(cp1250));
    var stale =
        mvc.perform(
                multipart(url)
                    .file(file)
                    .param("previewRevision", revision)
                    .with(user("admin").roles("ADMIN"))
                    .with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andReturn()
            .getFlashMap();
    assertThat(stale.keySet()).contains("bankStaleImportPreview");
    assertThat(
            ledger.verifiedStatementWindows(1, LocalDate.of(2077, 1, 1), LocalDate.of(2077, 2, 2)))
        .filteredOn(window -> window.accountId() == account)
        .hasSize(1);
    var refreshed = (BankStatementLedger.ImportPreview) stale.get("bankStaleImportPreview");
    assertThat(refreshed.newBookings()).isZero();
    assertThat(refreshed.duplicateBookings()).isEqualTo(1);
    assertThat(refreshed.revision()).isNotEqualTo(revision);
    mvc.perform(
            multipart(url)
                .file(file)
                .param("previewRevision", refreshed.revision())
                .with(user("admin").roles("ADMIN"))
                .with(csrf()))
        .andExpect(status().is3xxRedirection());
    assertThat(
            ledger.verifiedStatementWindows(1, LocalDate.of(2077, 1, 1), LocalDate.of(2077, 2, 2)))
        .filteredOn(window -> window.accountId() == account)
        .hasSize(2);
  }

  @Test
  void ruleGroupUsesThePreviewedTransactionScopeAndRejectsAnAlteredScope() throws Exception {
    long account = ledger.registerAccount(1, "00000000000000000000000006", "PLN");
    var january = LocalDate.of(2078, 1, 6);
    var july = january.plusMonths(6);
    long statement = syntheticStatement(account, "7", january, july);
    syntheticBooking(statement, 1, january, "Scope purchase", -5, 45);
    syntheticBooking(statement, 2, july, "Scope purchase", -5, 40);
    var url = "/portfolios/1/annual-bank-review/2078";
    mvc.perform(
            post(url + "/spending-rules")
                .param("operation", "Scope purchase")
                .param("sourceAccountId", Long.toString(account))
                .param("direction", "OUTGOING")
                .param("currency", "PLN")
                .param("economicKind", "SPENDING")
                .param("treatment", "ANNUAL_EXTRA")
                .with(user("admin").roles("ADMIN"))
                .with(csrf()))
        .andExpect(status().is3xxRedirection());
    var page =
        mvc.perform(
                get(url)
                    .param("through", january.toString())
                    .param("scope", "NEEDS_CLASSIFICATION")
                    .with(user("admin").roles("ADMIN")))
            .andExpect(status().isOk())
            .andReturn()
            .getModelAndView();
    assertThat(page.getModel().get("activeRuleGroups"))
        .isInstanceOfSatisfying(List.class, groups -> assertThat(groups).hasSize(1));
    var group =
        (BankSpendingReview.ActiveRuleGroup)
            ((List<?>) page.getModel().get("activeRuleGroups")).getFirst();
    assertThat(group.eligible()).containsExactly(new EntryId(statement, 1));
    var accept = url + "/review/accept-rule-group";
    var altered =
        mvc.perform(
                post(accept)
                    .param("revision", group.revision())
                    .param("from", january.toString())
                    .param("through", january.toString())
                    .param("scope", "NEEDS_CLASSIFICATION")
                    .with(user("admin").roles("ADMIN"))
                    .with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andReturn()
            .getFlashMap();
    assertThat(altered.keySet()).contains("bankReviewError");
    mvc.perform(
            post(accept)
                .param("revision", group.revision())
                .param("through", january.toString())
                .param("scope", "NEEDS_CLASSIFICATION")
                .with(user("admin").roles("ADMIN"))
                .with(csrf()))
        .andExpect(status().is3xxRedirection());
    assertThat(
            jdbc.queryForList(
                "SELECT source_ordinal FROM investory.bank_review_decision WHERE statement_id = ?",
                Integer.class,
                statement))
        .containsExactly(1);
  }

  @Test
  void refundGroupLinksToTheCrossYearOriginalInsteadOfSelectingRefundForAssignment()
      throws Exception {
    long account = ledger.registerAccount(1, "00000000000000000000000005", "PLN");
    var original = LocalDate.of(2078, 12, 31);
    var refund = original.plusDays(2);
    long statement = syntheticStatement(account, "8", original, refund);
    syntheticBooking(statement, 1, original, "Original for cross-year refund", -5, 45);
    syntheticBooking(statement, 2, refund, "Cross-year refund", 5, 50);
    jdbc.update(
        "INSERT INTO investory.bank_review_decision(statement_id, source_ordinal, kind) VALUES (?, 1, 'SPENDING')",
        statement);
    jdbc.update(
        """
        INSERT INTO investory.bank_review_decision
          (statement_id, source_ordinal, kind, related_statement_id, related_source_ordinal)
        VALUES (?, 2, 'REFUND', ?, 1)
        """,
        statement,
        statement);
    mvc.perform(
            get("/portfolios/1/annual-bank-review/2079")
                .param("scope", "NEEDS_ASSIGNMENT")
                .with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Refunds inherit the original purchase")))
        .andExpect(
            content()
                .string(containsString("/annual-bank-review/2078?booking=" + statement + "%3A1")))
        .andExpect(
            content().string(not(containsString("data-bank-group=\"" + statement + ":2\""))));
    var target =
        mvc.perform(
                get("/portfolios/1/annual-bank-review/2078")
                    .param("booking", statement + ":1")
                    .with(user("admin").roles("ADMIN")))
            .andExpect(status().isOk())
            .andReturn()
            .getModelAndView();
    assertThat(target.getModel().get("filteredRowKeys")).isEqualTo(List.of(statement + ":1"));
  }

  private long syntheticStatement(long account, String digest, LocalDate from, LocalDate through) {
    return jdbc.queryForObject(
        """
        INSERT INTO investory.bank_ledger_statement
          (account_id, source_sha256, period_start, period_end, opening_balance, closing_balance, transaction_count)
        VALUES (?, ?, ?, ?, 50, 40, 2) RETURNING id
        """,
        Long.class,
        account,
        digest.repeat(64),
        from,
        through);
  }

  private void syntheticBooking(
      long statement, int ordinal, LocalDate date, String description, int amount, int balance) {
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_transaction
          (statement_id, source_ordinal, booking_date, operation_date, description, signed_amount, balance_after)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        """,
        statement,
        ordinal,
        date,
        date,
        description,
        amount,
        balance);
  }

  @Test
  void configurableRulePreviewProtectsManualDecisionsAndAuditsExplicitBackfill() throws Exception {
    var day = LocalDate.of(2084, 2, 9);
    long account =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_account (profile_id, external_account_id, currency)
        VALUES (1, 'synthetic-rule-account', 'PLN') RETURNING id
        """,
            Long.class);
    long statement =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_statement
          (account_id, source_sha256, period_start, period_end, opening_balance, closing_balance, transaction_count)
        VALUES (?, ?, ?, ?, 250, 140, 3) RETURNING id
        """,
            Long.class,
            account,
            "d".repeat(64),
            day,
            day);
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_transaction
          (statement_id, source_ordinal, booking_date, operation_date, description, title,
           signed_amount, balance_after, counterparty_name)
        VALUES (?, 1, ?, ?, 'Synthetic international card operation', 'First purchase', -35, 215, 'Store'),
               (?, 2, ?, ?, 'Synthetic international card operation', 'Manual decision', -40, 175, 'Store'),
               (?, 3, ?, ?, 'Synthetic transfer', 'Different operation', -35, 140, 'Store')
        """,
        statement,
        day,
        day,
        statement,
        day,
        day,
        statement,
        day,
        day);
    jdbc.update(
        """
        INSERT INTO investory.bank_review_decision (statement_id, source_ordinal, kind)
        VALUES (?, 2, 'EXCEPTIONAL')
        """,
        statement);
    String url = "/portfolios/1/annual-bank-review/2084/spending-rules";
    var suggested =
        mvc.perform(
                post(url + "/suggest")
                    .with(user("admin").roles("ADMIN"))
                    .with(csrf())
                    .param("selected", statement + ":1", statement + ":2"))
            .andExpect(status().is3xxRedirection())
            .andReturn()
            .getFlashMap();
    assertThat(suggested.get("ruleDraft"))
        .isInstanceOfSatisfying(
            BankSpendingReview.RuleForm.class,
            rule -> {
              assertThat(rule.operation()).isEqualTo("synthetic international card operation");
              assertThat(rule.sourceAccountId()).isEqualTo(account);
              assertThat(rule.title()).isNull();
            });
    var params = new org.springframework.util.LinkedMultiValueMap<String, String>();
    params.add("operation", " SYNTHETIC  INTERNATIONAL CARD OPERATION ");
    params.add("sourceAccountId", Long.toString(account));
    params.add("direction", "OUTGOING");
    params.add("currency", "PLN");
    params.add("economicKind", "SPENDING");
    params.add("treatment", "ANNUAL_EXTRA");
    mvc.perform(post(url).with(user("admin").roles("ADMIN")).with(csrf()).params(params))
        .andExpect(status().is3xxRedirection());
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM investory.bank_spending_assignment WHERE statement_id = ?",
                Integer.class,
                statement))
        .isZero();
    var previewFlash =
        mvc.perform(
                post(url + "/retrospective")
                    .with(user("admin").roles("ADMIN"))
                    .with(csrf())
                    .params(params))
            .andExpect(status().is3xxRedirection())
            .andReturn()
            .getFlashMap();
    assertThat(previewFlash.get("rulePreview"))
        .isInstanceOfSatisfying(
            BankSpendingReview.RulePreview.class,
            preview -> {
              assertThat(preview.details())
                  .extracting(BankSpendingReview.PreviewRow::status)
                  .containsExactly(
                      "Eligible", "Protected decision, relationship, or incompatible output");
              assertThat(preview.totals().get("PLN")).isEqualByComparingTo("35");
            });
    mvc.perform(
            get("/portfolios/1/annual-bank-review/2084")
                .with(user("admin").roles("ADMIN"))
                .flashAttrs(previewFlash))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Rule match preview")))
        .andExpect(content().string(containsString("Protected decision")));
    var preview = (BankSpendingReview.RulePreview) previewFlash.get("rulePreview");
    mvc.perform(
            post(url + "/retrospective")
                .with(user("admin").roles("ADMIN"))
                .with(csrf())
                .params(params)
                .param("revision", preview.revision()))
        .andExpect(status().is3xxRedirection());
    assertThat(
            jdbc.queryForList(
                "SELECT kind FROM investory.bank_review_decision WHERE statement_id = ? ORDER BY source_ordinal",
                String.class,
                statement))
        .containsExactly("SPENDING", "EXCEPTIONAL");
    assertThat(
            jdbc.queryForObject(
                "SELECT treatment FROM investory.bank_spending_assignment WHERE statement_id = ? AND source_ordinal = 1",
                String.class,
                statement))
        .isEqualTo("ANNUAL_EXTRA");
    assertThat(
            jdbc.queryForObject(
                "SELECT actor FROM investory.bank_spending_rule_application WHERE statement_id = ? AND outcome = 'APPLIED'",
                String.class,
                statement))
        .isEqualTo("admin");
    assertThat(
            jdbc.queryForObject(
                "SELECT explanation FROM investory.bank_spending_rule_application WHERE statement_id = ? AND outcome = 'APPLIED'",
                String.class,
                statement))
        .contains("statement account", "statement operation");
    params.set("treatment", "RECURRING");
    mvc.perform(post(url).with(user("admin").roles("ADMIN")).with(csrf()).params(params))
        .andExpect(status().is3xxRedirection());
    long next =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_statement
          (account_id, source_sha256, period_start, period_end, opening_balance, closing_balance, transaction_count)
        VALUES (?, ?, ?, ?, 140, 115, 1) RETURNING id
        """,
            Long.class,
            account,
            "c".repeat(64),
            day.plusDays(1),
            day.plusDays(1));
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_transaction
          (statement_id, source_ordinal, booking_date, operation_date, description, signed_amount, balance_after)
        VALUES (?, 1, ?, ?, 'Synthetic international card operation', -25, 115)
        """,
        next,
        day.plusDays(1),
        day.plusDays(1));
    var spending = new BankSpendingReview(jdbc);
    var imported = ledger.transactions(1, day.plusDays(1), day.plusDays(1));
    assertThat(
            spending.applyRules(
                1,
                next,
                imported,
                java.util.Map.of(),
                java.util.Map.of(),
                java.util.Set.of(),
                java.util.Set.of(),
                "admin"))
        .isEqualTo(1);
    assertThat(spending.importRuleConflicts(1, 2084)).containsKey(next + ":1");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM investory.bank_review_decision WHERE statement_id = ?",
                Integer.class,
                next))
        .isZero();
  }

  @Test
  void manifestCardTopUpEstimateIsSuppressedByCoverageOrDestinationBookings() throws Exception {
    var day = LocalDate.of(2088, 1, 8);
    String checksum = "9a".repeat(32);
    long category =
        jdbc.queryForObject(
            "INSERT INTO investory.spending_category (portfolio_id, name) VALUES (1, 'Synthetic groceries and restaurants') RETURNING id",
            Long.class);
    long source = ledger.registerAccount(1, "synthetic-card-topup-source", "PLN");
    long destination = ledger.registerAccount(1, "synthetic-card-topup-destination", "PLN");
    long unrelated = ledger.registerAccount(1, "synthetic-card-topup-unrelated", "PLN");
    long statement =
        jdbc.queryForObject(
            """
            INSERT INTO investory.bank_ledger_statement
                (account_id, source_sha256, period_start, period_end, opening_balance,
                 closing_balance, transaction_count, verified_coverage)
            VALUES (?, ?, ?, ?, 100, 56, 6, true) RETURNING id
            """,
            Long.class,
            source,
            checksum,
            day,
            day);
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_transaction
            (statement_id, source_ordinal, booking_date, operation_date, description, title,
             signed_amount, balance_after, counterparty_account, counterparty_account_raw)
        VALUES (?, 1, ?, ?, 'ZAKUP PRZY UŻYCIU KARTY', ?, -20, 80, ?, ?),
               (?, 2, ?, ?, 'ZAKUP PRZY UŻYCIU KARTY', 'Other**1234*     /Dublin     DATA TRANSAKCJI: 2088-01-08', -10, 70, ?, ?),
               (?, 3, ?, ?, 'ZAKUP PRZY UŻYCIU KARTY', 'Revolut', -11, 59, null, null),
               (?, 4, ?, ?, 'ZAKUP PRZY UŻYCIU KARTY', 'Revolut', -1, 58, 'synthetic-known-account', ?),
               (?, 5, ?, ?, 'ZAKUP PRZY UŻYCIU KARTY', 'Revolut', -1, 57, ?, 'synthetic-known-account'),
               (?, 6, ?, ?, 'PRZELEW', 'Revolut', -1, 56, ?, ?)
        """,
        statement,
        day,
        day,
        "Revolut**1234*     /Dublin     DATA TRANSAKCJI: 2088-01-08",
        "''",
        "''",
        statement,
        day,
        day,
        "''",
        "''",
        statement,
        day,
        day,
        statement,
        day,
        day,
        "''",
        statement,
        day,
        day,
        "''",
        statement,
        day,
        day,
        "''",
        "''");
    String base = "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/";
    String payload =
        """
        {"id":"synthetic-card-top-up", "reviewActions":[
          {"id":"top-up", "evidence":"Owner-confirmed household spending allocation.", "supersede":false,
           "booking":{"statementSha256":"%s","account":"synthetic-card-topup-source",
             "ordinal":%d,"bookingDate":"%s","signedAmount":%d,"currency":"PLN"},
           "kind":"ESTIMATED_ALLOCATION","estimateCoverageAccountId":%d,
           "assignment":{"categoryId":%d,"treatment":"RECURRING"}}
        ]}
        """;
    for (long invalidAnchor : List.of(source, unrelated, Long.MAX_VALUE)) {
      mvc.perform(
              post(base + "dry-run")
                  .with(csrf())
                  .with(user("admin").roles("ADMIN"))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(payload.formatted(checksum, 1, day, -20, invalidAnchor, category)))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.reconciliation.conflicts").isNotEmpty());
    }
    ledger.configureAccount(
        1, destination, "Synthetic household wallet", AccountRole.EVERYDAY_SPENDING, true);
    for (int ordinal : List.of(2, 4, 5, 6)) {
      mvc.perform(
              post(base + "dry-run")
                  .with(csrf())
                  .with(user("admin").roles("ADMIN"))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      payload.formatted(
                          checksum, ordinal, day, ordinal == 2 ? -10 : -1, destination, category)))
          .andExpect(status().isOk())
          .andExpect(
              jsonPath("$.reconciliation.conflicts[0]", containsString("card estimate requires")));
    }
    var manifest =
        json.readValue(
            payload.formatted(checksum, 1, day, -20, destination, category), Manifest.class);
    applyManifest(base, manifest);
    assertThat(
            jdbc.queryForObject(
                "SELECT counterparty_account || counterparty_account_raw FROM investory.bank_ledger_transaction WHERE statement_id = ? AND source_ordinal = 1",
                String.class,
                statement))
        .isEqualTo("''''");
    String csv = "/portfolios/1/annual-bank-review/2088/totals.csv";
    mvc.perform(get(csv).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("2088,PLN,-44,0,0,20,")));
    assertCardTopUpReport(statement, 1, "REVIEW", "0", false);

    jdbc.update(
        """
            INSERT INTO investory.bank_ledger_statement
                (account_id, source_sha256, period_start, period_end, opening_balance,
                 closing_balance, transaction_count, verified_coverage)
            VALUES (?, ?, ?, ?, 10, 10, 0, true)
            """,
        destination,
        "9b".repeat(32),
        day,
        day);
    mvc.perform(get(csv).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("2088,PLN,-44,0,0,0,0,true,-20,")));
    assertCardTopUpReport(statement, 1, "COVERED_CARD_TOP_UP", "0", true);
    ledger.configureAccount(1, destination, "Synthetic household wallet", AccountRole.FAMILY, true);
    assertCardTopUpReport(statement, 1, "REVIEW", "0", true);
    ledger.configureAccount(
        1, destination, "Synthetic household wallet", AccountRole.EVERYDAY_SPENDING, true);

    ledger.configureAccount(
        1, unrelated, "Second synthetic household wallet", AccountRole.EVERYDAY_SPENDING, true);
    applyManifest(
        base,
        json.readValue(
            payload
                .formatted(checksum, 3, day, -11, unrelated, category)
                .replace("synthetic-card-top-up", "synthetic-card-top-up-bookings"),
            Manifest.class));
    mvc.perform(get(csv).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("2088,PLN,-44,0,0,11,")));
    long destinationStatement =
        jdbc.queryForObject(
            """
            INSERT INTO investory.bank_ledger_statement
                (account_id, source_sha256, period_start, period_end, opening_balance,
                 closing_balance, transaction_count, verified_coverage)
            VALUES (?, ?, ?, ?, 10, 3, 1, false) RETURNING id
            """,
            Long.class,
            unrelated,
            "9c".repeat(32),
            day,
            day);
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_transaction
            (statement_id, source_ordinal, booking_date, operation_date, description,
             signed_amount, balance_after)
        VALUES (?, 1, ?, ?, 'Synthetic destination groceries', -7, 3)
        """,
        destinationStatement,
        day,
        day);
    jdbc.update(
        "INSERT INTO investory.bank_review_decision (statement_id, source_ordinal, kind) VALUES (?, 1, 'SPENDING')",
        destinationStatement);
    mvc.perform(get(csv).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("2088,PLN,-51,0,7,0,0,true,-31,")));
    assertCardTopUpReport(statement, 3, "COVERED_CARD_TOP_UP", "7", true);

    var spendingOverride =
        new Manifest(
            "synthetic-card-top-up-spending-override",
            List.of(),
            List.of(),
            List.of(
                new BankBaselineManifest.ReviewAction(
                    "top-up",
                    "Synthetic attempted booked spending override",
                    true,
                    new Booking(
                        checksum,
                        "synthetic-card-topup-source",
                        3,
                        day,
                        new BigDecimal("-11"),
                        "PLN"),
                    Kind.SPENDING,
                    new BankBaselineManifest.BudgetAssignment(
                        category, BankSpendingReview.Treatment.RECURRING),
                    null)));
    var dryRun =
        mvc.perform(
                post(base + "dry-run")
                    .with(csrf())
                    .with(user("admin").roles("ADMIN"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(spendingOverride)))
            .andExpect(status().isOk())
            .andReturn();
    var bulk =
        mvc.perform(
                post("/portfolios/1/annual-bank-review/2088/review")
                    .with(csrf())
                    .with(user("admin").roles("ADMIN"))
                    .param("selected", statement + ":3")
                    .param("classification", "SPENDING")
                    .param("treatment", "RECURRING")
                    .param("categoryId", Long.toString(category)))
            .andExpect(status().is3xxRedirection())
            .andReturn();
    var preview = json.readTree(dryRun.getResponse().getContentAsString());
    assertAll(
        () -> assertThat(preview.path("reconciliation").path("conflicts").size()).isPositive(),
        () -> assertThat(bulk.getFlashMap().keySet()).contains("bankReviewError"));
    mvc.perform(
            post(base + "apply")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        new BankBaselineManifestController.Apply(
                            spendingOverride, preview.path("previewSha256").asString()))))
        .andExpect(status().isConflict());
    assertThat(
            BankReviewEvidence.decisions(1, jdbc)
                .get(new EntryId(statement, 3))
                .estimateCoverageAccountId())
        .isEqualTo(unrelated);
    mvc.perform(get(csv).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("2088,PLN,-51,0,7,0,")));

    var creditDate = day.plusDays(1);
    String creditChecksum = "9d".repeat(32);
    long creditStatement =
        jdbc.queryForObject(
            """
            INSERT INTO investory.bank_ledger_statement
                (account_id, source_sha256, period_start, period_end, opening_balance,
                 closing_balance, transaction_count, verified_coverage)
            VALUES (?, ?, ?, ?, 3, 14, 1, false) RETURNING id
            """,
            Long.class,
            unrelated,
            creditChecksum,
            creditDate,
            creditDate);
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_transaction
            (statement_id, source_ordinal, booking_date, operation_date, description,
             signed_amount, balance_after)
        VALUES (?, 1, ?, ?, 'Synthetic wallet credit', 11, 14)
        """,
        creditStatement,
        creditDate,
        creditDate);
    var walletCredit =
        new Booking(
            creditChecksum,
            "synthetic-card-topup-unrelated",
            1,
            creditDate,
            new BigDecimal("11"),
            "PLN");
    applyManifest(
        base,
        new Manifest(
            "synthetic-card-top-up-reconciled",
            List.of(
                new Compensation(
                    "wallet-movement",
                    "Synthetic evidence links both legs of the wallet movement",
                    true,
                    List.of(
                        spendingOverride.reviewActions().getFirst().booking(), walletCredit)))));
    assertThat(BankReviewEvidence.decisions(1, jdbc).get(new EntryId(statement, 3)).kind())
        .isEqualTo(Kind.COMPENSATION);
    assertThat(
            json.treeToValue(
                    auditedPriorDecision(
                        "synthetic-card-top-up-reconciled", "{groups,0,before,0,current,decision}"),
                    Decision.class)
                .estimateCoverageAccountId())
        .isEqualTo(unrelated);
    mvc.perform(get(csv).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("2088,PLN,-40,0,7,0,")));
  }

  private void assertCardTopUpReport(
      long statement, int ordinal, String kind, String spending, boolean coverageAvailable) {
    var start = LocalDate.of(2088, 1, 1);
    var end = start.plusYears(1).minusDays(1);
    var report =
        BankReviewEvidence.report(
            2088,
            ledger.transactions(1, start, end),
            BankReviewEvidence.decisions(1, jdbc),
            ledger.accounts(1),
            coverageAvailable ? ledger.statementCoverage(1, start, end) : Map.of());
    var id = new EntryId(statement, ordinal);
    assertThat(report.bookings())
        .filteredOn(booking -> booking.entry().id().equals(id))
        .singleElement()
        .satisfies(
            booking -> {
              assertThat(booking.kind().name()).isEqualTo(kind);
              assertThat(booking.entry().counterpartyAccount()).isNull();
              assertThat(report.spendingAmounts(booking)).isEmpty();
            });
    assertThat(report.needsReview().contains(id)).isEqualTo("REVIEW".equals(kind));
    assertThat(report.totals().get("PLN").spending()).isEqualByComparingTo(spending);
  }

  private JsonNode auditedPriorDecision(String manifestId, String path) {
    return json.readTree(
        jdbc.queryForObject(
            """
            SELECT (reconciliation #> CAST(? AS text[]))::text
            FROM investory.bank_review_manifest_audit
            WHERE portfolio_id = 1 AND manifest_id = ?
            """,
            String.class,
            path,
            manifestId));
  }

  @Test
  void manifestConfirmsAndExplicitlyReplacesWithdrawalEstimate() throws Exception {
    var day = LocalDate.of(2083, 1, 8);
    String checksum = "e".repeat(64);
    String account = "synthetic-cash-review";
    long category =
        jdbc.queryForObject(
            """
        INSERT INTO investory.spending_category (portfolio_id, name)
        VALUES (1, 'Synthetic household cash') RETURNING id
        """,
            Long.class);
    long accountId =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_account (profile_id, external_account_id, currency)
        VALUES (1, ?, 'PLN') RETURNING id
        """,
            Long.class,
            account);
    long statement =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_statement
          (account_id, source_sha256, period_start, period_end, opening_balance, closing_balance, transaction_count)
        VALUES (?, ?, ?, ?, 200, 23, 2) RETURNING id
        """,
            Long.class,
            accountId,
            checksum,
            day,
            day);
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_transaction
          (statement_id, source_ordinal, booking_date, operation_date, description, signed_amount, balance_after)
        VALUES (?, 1, ?, ?, 'Synthetic ATM', -175, 25), (?, 2, ?, ?, 'Synthetic ATM fee', -2, 23)
        """,
        statement,
        day,
        day,
        statement,
        day,
        day);
    var principal = new Booking(checksum, account, 1, day, new BigDecimal("-175"), "PLN");
    var fee = new Booking(checksum, account, 2, day, new BigDecimal("-2"), "PLN");
    var assignment =
        new BankBaselineManifest.BudgetAssignment(category, BankSpendingReview.Treatment.RECURRING);
    String base = "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/";
    var noCategory =
        new Manifest(
            "synthetic-withdrawal-invalid",
            List.of(),
            List.of(),
            List.of(
                new BankBaselineManifest.ReviewAction(
                    "principal",
                    "Confirmed principal",
                    false,
                    principal,
                    Kind.ESTIMATED_WITHDRAWAL,
                    null,
                    null)));
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(noCategory)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.reconciliation.conflicts[0]")
                .value(containsString("annual-extra category")));
    var confirmation =
        new Manifest(
            "synthetic-withdrawal-v1",
            List.of(),
            List.of(),
            List.of(
                new BankBaselineManifest.ReviewAction(
                    "principal",
                    "Confirmed principal",
                    false,
                    principal,
                    Kind.ESTIMATED_WITHDRAWAL,
                    assignment,
                    null),
                new BankBaselineManifest.ReviewAction(
                    "fee", "Separate ATM fee", false, fee, Kind.SPENDING, assignment, null)));
    applyManifest(base, confirmation);
    String csv = "/portfolios/1/annual-bank-review/2083/totals.csv";
    mvc.perform(get(csv).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("2083,PLN,-177,0,2,175,")));
    var uncategorizedExtra =
        new Manifest(
            "synthetic-withdrawal-extra-uncategorized",
            List.of(),
            List.of(),
            List.of(
                new BankBaselineManifest.ReviewAction(
                    "principal",
                    "Confirmed annual extra treatment",
                    true,
                    principal,
                    null,
                    new BankBaselineManifest.BudgetAssignment(
                        null, BankSpendingReview.Treatment.ANNUAL_EXTRA),
                    null)));
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(uncategorizedExtra)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.reconciliation.conflicts[0]").value(containsString("confirmed recurring")));
    var extra =
        new Manifest(
            "synthetic-withdrawal-extra",
            List.of(),
            List.of(),
            List.of(
                new BankBaselineManifest.ReviewAction(
                    "principal",
                    "Confirmed annual extra treatment",
                    true,
                    principal,
                    null,
                    new BankBaselineManifest.BudgetAssignment(
                        category, BankSpendingReview.Treatment.ANNUAL_EXTRA),
                    null)));
    applyManifest(base, extra);
    var prior =
        auditedPriorDecision("synthetic-withdrawal-extra", "{reviews,0,before,current,decision}");
    assertThat(prior.path("kind").asString()).isEqualTo("ESTIMATED_WITHDRAWAL");
    assertThat(prior.has("estimateCoverageAccountId")).isFalse();
    assertThat(
            jdbc.queryForObject(
                "SELECT treatment FROM investory.bank_spending_assignment WHERE statement_id = ? AND source_ordinal = 1",
                String.class,
                statement))
        .isEqualTo("ANNUAL_EXTRA");
    mvc.perform(get(csv).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("2083,PLN,-177,0,2,175,")));
    var replacement =
        new Manifest(
            "synthetic-withdrawal-v2",
            List.of(),
            List.of(),
            List.of(
                new BankBaselineManifest.ReviewAction(
                    "principal",
                    "Verified cash detail replaces estimate",
                    true,
                    principal,
                    Kind.CASH_WITHDRAWAL,
                    null,
                    null)));
    applyManifest(base, replacement);
    mvc.perform(get(csv).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("2083,PLN,-177,0,2,0,")));
    assertThat(
            jdbc.queryForObject(
                """
        SELECT category_id FROM investory.bank_spending_assignment
        WHERE statement_id = ? AND source_ordinal = 1
        """,
                Long.class,
                statement))
        .isNull();
  }

  @Test
  void classifiesUnallocatedRentalCostsThroughBothFormsAndAuditedManifest() throws Exception {
    int year = 2011;
    var start = LocalDate.of(year, 1, 1);
    var end = start.withMonth(12).withDayOfMonth(31);
    String externalAccount = "synthetic-unallocated-rental";
    String sha = "ab".repeat(32);
    long account =
        jdbc.queryForObject(
            """
            INSERT INTO investory.bank_ledger_account (profile_id, external_account_id, currency)
            VALUES (1, ?, 'PLN') RETURNING id
            """,
            Long.class,
            externalAccount);
    long statement =
        jdbc.queryForObject(
            """
            INSERT INTO investory.bank_ledger_statement
              (account_id, source_sha256, period_start, period_end, opening_balance,
               closing_balance, transaction_count, verified_coverage)
            VALUES (?, ?, ?, ?, 100, 40, 3, true) RETURNING id
            """,
            Long.class,
            account,
            sha,
            start,
            end);
    for (int ordinal = 1; ordinal <= 3; ordinal++) {
      jdbc.update(
          """
          INSERT INTO investory.bank_ledger_transaction
            (statement_id, source_ordinal, booking_date, operation_date, description,
             signed_amount, balance_after)
          VALUES (?, ?, ?, ?, 'Synthetic property cost', ?, ?)
          """,
          statement,
          ordinal,
          start.plusDays(ordinal),
          start.plusDays(ordinal),
          -10 * ordinal,
          100 - 5 * ordinal * (ordinal + 1));
    }
    String page = "/portfolios/1/annual-bank-review/" + year;
    for (var route : List.of("decisions", "review")) {
      mvc.perform(
              post(page + "/" + route)
                  .with(csrf())
                  .with(user("admin").roles("ADMIN"))
                  .param("selected", statement + (route.equals("decisions") ? ":1" : ":2"))
                  .param("classification", "RENTAL_COST"))
          .andExpect(status().is3xxRedirection())
          .andExpect(
              result ->
                  assertThat(result.getFlashMap().keySet()).doesNotContain("bankReviewError"));
    }
    var action =
        new BankBaselineManifest.ReviewAction(
            "third-cost",
            "Synthetic evidence confirms a rental cost, but not which property",
            false,
            new Booking(sha, externalAccount, 3, start.plusDays(3), new BigDecimal("-30"), "PLN"),
            Kind.RENTAL_COST,
            null,
            null);
    applyManifest(
        "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/",
        new Manifest("synthetic-unallocated-rental", List.of(), List.of(), List.of(action)));
    assertThat(
            BankReviewEvidence.decisions(1, jdbc).entrySet().stream()
                .filter(entry -> entry.getKey().statementId() == statement)
                .map(Map.Entry::getValue))
        .hasSize(3)
        .allMatch(
            decision -> decision.kind() == Kind.RENTAL_COST && decision.rentalAssetId() == null);
    mvc.perform(get(page).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Rental operating cost")))
        .andExpect(content().string(containsString(">Unallocated</div>")));
    var totalsCsv =
        mvc.perform(get(page + "/totals.csv").with(user("admin").roles("ADMIN")))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString()
            .lines()
            .toList();
    var columns = List.of(totalsCsv.getFirst().split(","));
    var pln =
        totalsCsv.stream()
            .filter(line -> line.startsWith(year + ",PLN,"))
            .findFirst()
            .orElseThrow()
            .split(",");
    assertThat(new BigDecimal(pln[columns.indexOf("rental_cost_cash")]))
        .isEqualByComparingTo("-60");
    assertThat(new BigDecimal(pln[columns.indexOf("net_classified_spending")])).isZero();
    var presentation = mock(RetirementPresentationApi.class);
    when(presentation.toDisplay(BigDecimal.ZERO, CurrencyType.PLN)).thenReturn(BigDecimal.ZERO);
    var comparison =
        new AnnualCostsSpendingComparison(
                ledger,
                jdbc,
                mock(RetirementAnnualCostsApi.class),
                (amount, target, from, date) -> amount,
                presentation)
            .loadObserved(1, CurrencyType.PLN, new Period(start, end, 12, true));
    assertThat(comparison.unclassifiedCount()).isZero();
    assertThat(comparison.unassignedCount()).isZero();
    assertThat(comparison.grossActual()).isZero();
    assertThat(comparison.fullyCoveredAccounts()).isEqualTo(1);
    assertThat(comparison.total().variance()).isZero();
  }

  @Test
  void explicitRentalCoverageReplacesAnEstimateWithoutAddingABankBooking() throws Exception {
    var month = LocalDate.of(2082, 2, 1);
    long asset =
        jdbc.queryForObject(
            """
        INSERT INTO investory.real_estate (portfolio_id, name, currency, value, acquisition_date)
        VALUES (1, 'Synthetic rental holding', 'PLN', 30700, DATE '2024-01-01') RETURNING id
        """,
            Long.class);
    var purpose = BankRentalCoverage.Purpose.RECEIPT;
    var estimate =
        new BankRentalCoverage.Item(
            asset,
            month,
            purpose,
            CurrencyType.PLN,
            new BigDecimal("135"),
            true,
            "Synthetic monthly rent forecast",
            null);
    String base = "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/";
    var draft =
        new Manifest(
            "synthetic-rent-v1",
            List.of(),
            List.of(),
            List.of(),
            List.of(new BankRentalCoverage.Action(estimate, false)));
    applyManifest(base, draft);
    var page = "/portfolios/1/annual-bank-review/2082";
    mvc.perform(get(page).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Synthetic monthly rent forecast")));

    var booking =
        new Booking(
            "f".repeat(64),
            "synthetic-rental-cash",
            1,
            month.plusDays(4),
            new BigDecimal("140"),
            "PLN");
    long account =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_account (profile_id, external_account_id, currency)
        VALUES (1, ?, 'PLN') RETURNING id
        """,
            Long.class,
            booking.account());
    long statement =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_statement
          (account_id, source_sha256, period_start, period_end, opening_balance, closing_balance, transaction_count)
        VALUES (?, ?, ?, ?, 0, 140, 1) RETURNING id
        """,
            Long.class,
            account,
            booking.statementSha256(),
            month,
            month.plusDays(26));
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_transaction
          (statement_id, source_ordinal, booking_date, operation_date, description, signed_amount, balance_after)
        VALUES (?, 1, ?, ?, 'Synthetic rental cash', 140, 140)
        """,
        statement,
        booking.bookingDate(),
        booking.bookingDate());
    var classified =
        new BankBaselineManifest.ReviewAction(
            "synthetic-rental-classification",
            "Synthetic proven receipt",
            false,
            booking,
            Kind.RENTAL_RECEIPT,
            null,
            null,
            asset,
            null);
    var covered =
        new BankRentalCoverage.Item(
            asset,
            month,
            purpose,
            CurrencyType.PLN,
            estimate.amount(),
            true,
            "Synthetic import replaces estimate",
            booking);
    var manifest =
        new Manifest(
            "synthetic-rent-v2",
            List.of(),
            List.of(),
            List.of(classified),
            List.of(new BankRentalCoverage.Action(covered, true)));
    applyManifest(base, manifest);
    mvc.perform(
            get(page)
                .param("rentalAssetId", Long.toString(asset))
                .with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Replaced by booking")))
        .andExpect(content().string(containsString("Synthetic rental cash")));
    assertThat(
            jdbc.queryForList(
                "SELECT signed_amount FROM investory.bank_ledger_transaction WHERE statement_id = ?",
                BigDecimal.class,
                statement))
        .containsExactly(new BigDecimal("140"));
  }

  private void applyManifest(String base, Manifest manifest) throws Exception {
    var fingerprint = manifestPreview(base, manifest);
    mvc.perform(
            post(base + "apply")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        new BankBaselineManifestController.Apply(manifest, fingerprint))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.applied").value(true));
  }

  @Test
  void compensationManifestProtectsNewManualDecisionsAndRetriesWithoutChangingBookedCash()
      throws Exception {
    var january = LocalDate.of(2080, 1, 31);
    var account = "synthetic-compensation";
    var checksum = "b".repeat(64);
    Long accountId =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_account (profile_id, external_account_id, currency)
        VALUES (1, ?, 'PLN') RETURNING id
        """,
            Long.class,
            account);
    Long statement =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_statement
          (account_id, source_sha256, period_start, period_end, opening_balance, closing_balance, transaction_count)
        VALUES (?, ?, ?, ?, 500, 500, 3) RETURNING id
        """,
            Long.class,
            accountId,
            checksum,
            january,
            january.plusDays(2));
    var bookings =
        List.of(
            new Booking(checksum, account, 1, january, new BigDecimal("-400.00"), "PLN"),
            new Booking(checksum, account, 2, january.plusDays(1), new BigDecimal("-9.00"), "PLN"),
            new Booking(
                checksum, account, 3, january.plusDays(2), new BigDecimal("409.00"), "PLN"));
    BigDecimal balance = new BigDecimal("500");
    for (var booking : bookings) {
      balance = balance.add(booking.signedAmount());
      jdbc.update(
          """
          INSERT INTO investory.bank_ledger_transaction
            (statement_id, source_ordinal, booking_date, operation_date, description, signed_amount, balance_after)
          VALUES (?, ?, ?, ?, 'Synthetic compensation', ?, ?)
          """,
          statement,
          booking.ordinal(),
          booking.bookingDate(),
          booking.bookingDate(),
          booking.signedAmount(),
          balance);
    }
    var overlapChecksum = "c".repeat(64);
    long overlapStatement =
        jdbc.queryForObject(
            """
            INSERT INTO investory.bank_ledger_statement
                (account_id, source_sha256, period_start, period_end, opening_balance,
                 closing_balance, transaction_count, verified_coverage)
            VALUES (?, ?, ?, ?, 91, 500, 1, true) RETURNING id
            """,
            Long.class,
            accountId,
            overlapChecksum,
            january.plusDays(2),
            january.plusDays(2));
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_duplicate_booking
            (statement_id, source_ordinal, canonical_statement_id, canonical_source_ordinal)
        VALUES (?, 1, ?, 3)
        """,
        overlapStatement,
        statement);
    var manifestBookings =
        List.of(
            bookings.getFirst(),
            bookings.get(1),
            new Booking(
                overlapChecksum, account, 1, january.plusDays(2), new BigDecimal("409.00"), "PLN"));
    var manifest =
        new Manifest(
            "synthetic-v1",
            List.of(
                new Compensation(
                    "synthetic-case", "Synthetic matching evidence", true, manifestBookings)));
    String base = "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/";
    String dryRun = manifestPreview(base, manifest);
    jdbc.update(
        """
        INSERT INTO investory.bank_review_decision (statement_id, source_ordinal, kind)
        VALUES (?, 3, 'INCOME')
        """,
        statement);
    String staleApply =
        json.writeValueAsString(new BankBaselineManifestController.Apply(manifest, dryRun));
    mvc.perform(
            post(base + "apply")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(staleApply))
        .andExpect(status().isConflict());
    var current = manifestPreview(base, manifest);
    assertThat(current).isNotEqualTo(dryRun);
    String apply =
        json.writeValueAsString(new BankBaselineManifestController.Apply(manifest, current));
    for (int repeat = 0; repeat < 2; repeat++) {
      mvc.perform(
              post(base + "apply")
                  .with(csrf())
                  .with(user("admin").roles("ADMIN"))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(apply))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.applied").value(true))
          .andExpect(
              jsonPath("$.reconciliation.groups[0].before[2].current.decision.kind")
                  .value("INCOME"));
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM investory.bank_review_manifest_audit WHERE manifest_id = 'synthetic-v1'",
                Integer.class))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForList(
                "SELECT kind FROM investory.bank_review_decision WHERE statement_id = ? ORDER BY source_ordinal",
                String.class,
                statement))
        .containsExactly("COMPENSATION", "COMPENSATION", "COMPENSATION");
    assertThat(
            jdbc.queryForList(
                "SELECT signed_amount FROM investory.bank_ledger_transaction WHERE statement_id = ? ORDER BY source_ordinal",
                BigDecimal.class,
                statement))
        .containsExactlyElementsOf(bookings.stream().map(Booking::signedAmount).toList());
  }

  @Test
  void splitRefundUsesBothOriginalsAndRejectsAnAllocationAboveTheRemainingCap() throws Exception {
    var january = LocalDate.of(2081, 1, 31);
    var account = "synthetic-split-refund";
    var checksum = "d".repeat(64);
    Long accountId =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_account (profile_id, external_account_id, currency)
        VALUES (1, ?, 'PLN') RETURNING id
        """,
            Long.class,
            account);
    Long statement =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_statement
          (account_id, source_sha256, period_start, period_end, opening_balance, closing_balance, transaction_count)
        VALUES (?, ?, ?, ?, 500, 470, 4) RETURNING id
        """,
            Long.class,
            accountId,
            checksum,
            january,
            january.plusDays(3));
    var bookings =
        List.of(
            new Booking(checksum, account, 1, january, new BigDecimal("-60"), "PLN"),
            new Booking(checksum, account, 2, january.plusDays(1), new BigDecimal("-80"), "PLN"),
            new Booking(checksum, account, 3, january.plusDays(2), new BigDecimal("100"), "PLN"),
            new Booking(checksum, account, 4, january.plusDays(3), new BigDecimal("10"), "PLN"));
    var balance = new BigDecimal("500");
    for (var booking : bookings) {
      balance = balance.add(booking.signedAmount());
      jdbc.update(
          """
          INSERT INTO investory.bank_ledger_transaction
            (statement_id, source_ordinal, booking_date, operation_date, description, signed_amount, balance_after)
          VALUES (?, ?, ?, ?, 'Synthetic split refund', ?, ?)
          """,
          statement,
          booking.ordinal(),
          booking.bookingDate(),
          booking.bookingDate(),
          booking.signedAmount(),
          balance);
    }
    jdbc.update(
        """
        INSERT INTO investory.bank_review_decision (statement_id, source_ordinal, kind)
        VALUES (?, 1, 'SPENDING'), (?, 2, 'SPENDING')
        """,
        statement,
        statement);
    var split =
        new BankBaselineManifest.SplitRefund(
            "split",
            "Synthetic receipt",
            false,
            bookings.get(2),
            List.of(
                new BankBaselineManifest.RefundLeg(bookings.get(0), new BigDecimal("55")),
                new BankBaselineManifest.RefundLeg(bookings.get(1), new BigDecimal("45"))));
    var manifest = new Manifest("synthetic-split-v1", List.of(), List.of(split));
    String base = "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/";
    String preview = manifestPreview(base, manifest);
    var apply =
        json.writeValueAsString(new BankBaselineManifestController.Apply(manifest, preview));
    for (int repeat = 0; repeat < 2; repeat++) {
      mvc.perform(
              post(base + "apply")
                  .with(csrf())
                  .with(user("admin").roles("ADMIN"))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(apply))
          .andExpect(status().isOk())
          .andExpect(
              jsonPath("$.reconciliation.refunds[0].proposed.allocations.length()").value(2));
    }
    var decisions = BankReviewEvidence.decisions(1L, jdbc);
    assertThat(
            decisions
                .get(
                    new com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId(
                        statement, 3))
                .allocations())
        .extracting(
            com.smartbox.investory.profile.application.AnnualBankCashFlows.Allocation::amount)
        .usingElementComparator(BigDecimal::compareTo)
        .containsExactly(new BigDecimal("55"), new BigDecimal("45"));
    jdbc.update(
        """
        INSERT INTO investory.bank_spending_assignment
          (statement_id, source_ordinal, portfolio_id, treatment)
        VALUES (?, 1, 1, 'ANNUAL_EXTRA'), (?, 2, 1, 'OUTSIDE_BUDGET')
        """,
        statement,
        statement);
    var normalizedReviewUrl = "/portfolios/1/annual-bank-review/2081";
    var partialRefund =
        mvc.perform(
                get(normalizedReviewUrl)
                    .param("normalized", "true")
                    .param("scope", "ALL")
                    .param("spendingBucket", "ANNUAL_EXTRA_UNCATEGORIZED")
                    .with(user("admin").roles("ADMIN")))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(partialRefund)
        .containsOnlyOnce("Refund credit in selected scope: 55 PLN")
        .containsPattern(">100(?:\\.0+)? PLN</span>")
        .contains("?booking=" + statement + "%3A1", "?booking=" + statement + "%3A2");
    mvc.perform(
            get(normalizedReviewUrl)
                .param("normalized", "true")
                .param("scope", "ALL")
                .param("spendingBucket", "ALL_SPENDING")
                .with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Refund credit in selected scope: 100 PLN")));
    mvc.perform(
            get(normalizedReviewUrl)
                .param("normalized", "true")
                .param("scope", "ALL")
                .param("spendingBucket", "RECURRING")
                .with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(
            content()
                .string(
                    org.hamcrest.Matchers.not(containsString("Refund credit in selected scope"))));
    jdbc.update(
        "DELETE FROM investory.bank_spending_assignment WHERE statement_id = ? AND source_ordinal IN (1, 2)",
        statement);
    var invalid =
        new Manifest(
            "synthetic-split-v2",
            List.of(),
            List.of(
                new BankBaselineManifest.SplitRefund(
                    "over-cap",
                    "Synthetic receipt",
                    false,
                    bookings.get(3),
                    List.of(
                        new BankBaselineManifest.RefundLeg(bookings.get(0), new BigDecimal("6")),
                        new BankBaselineManifest.RefundLeg(
                            bookings.get(1), new BigDecimal("4"))))));
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(invalid)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.reconciliation.conflicts[0]")
                .value(org.hamcrest.Matchers.containsString("remaining caps")));

    var review =
        new Manifest(
            "synthetic-review-v1",
            List.of(),
            List.of(
                new BankBaselineManifest.SplitRefund(
                    "revised-split",
                    "Synthetic revised receipt",
                    true,
                    bookings.get(2),
                    List.of(
                        new BankBaselineManifest.RefundLeg(bookings.get(0), new BigDecimal("50")),
                        new BankBaselineManifest.RefundLeg(
                            bookings.get(1), new BigDecimal("50"))))),
            List.of(
                new BankBaselineManifest.ReviewAction(
                    "exceptional",
                    "Synthetic exceptional receipt",
                    false,
                    bookings.get(3),
                    Kind.EXCEPTIONAL,
                    null,
                    new BankBaselineManifest.Normalization(
                        true, "Synthetic one-off normalization")),
                new BankBaselineManifest.ReviewAction(
                    "outside",
                    "Synthetic outside purchase",
                    false,
                    bookings.get(0),
                    null,
                    new BankBaselineManifest.BudgetAssignment(
                        null, BankSpendingReview.Treatment.OUTSIDE_BUDGET),
                    null)));
    var reviewPreview = manifestPreview(base, review);
    assertThat(BankReviewEvidence.decisions(1L, jdbc))
        .doesNotContainKey(
            new com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId(
                statement, 4));
    mvc.perform(
            post(base + "apply")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        new BankBaselineManifestController.Apply(review, reviewPreview))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.reconciliation.reviews.length()").value(2));
    assertThat(
            jdbc.queryForObject(
                "SELECT kind FROM investory.bank_review_decision WHERE statement_id = ? AND source_ordinal = 4",
                String.class,
                statement))
        .isEqualTo("EXCEPTIONAL");
    assertThat(
            jdbc.queryForObject(
                "SELECT treatment FROM investory.bank_spending_assignment WHERE statement_id = ? AND source_ordinal = 1",
                String.class,
                statement))
        .isEqualTo("OUTSIDE_BUDGET");
    assertThat(
            jdbc.queryForObject(
                "SELECT reason FROM investory.bank_review_normalization_exclusion WHERE statement_id = ? AND source_ordinal = 4",
                String.class,
                statement))
        .isEqualTo("Synthetic one-off normalization");
  }

  @Test
  void auditedCancellationProtectsExistingExclusionsAndIsNeutralAcrossMonths() throws Exception {
    int year = 2184;
    var january = LocalDate.of(year, 1, 31);
    var account = "00000000000000000000002084";
    var checksum = "9".repeat(64);
    long accountId = ledger.registerAccount(1, account, "PLN");
    long statement =
        jdbc.queryForObject(
            """
            INSERT INTO investory.bank_ledger_statement
                (account_id, source_sha256, period_start, period_end, opening_balance,
                 closing_balance, transaction_count, verified_coverage)
            VALUES (?, ?, ?, ?, 500, 500, 3, true) RETURNING id
            """,
            Long.class,
            accountId,
            checksum,
            january,
            january.plusDays(2));
    var amounts = List.of(new BigDecimal("-112"), new BigDecimal("-74"), new BigDecimal("186"));
    var bookings = new java.util.ArrayList<Booking>();
    var balance = new BigDecimal("500");
    for (int i = 0; i < amounts.size(); i++) {
      var day = january.plusDays(i);
      balance = balance.add(amounts.get(i));
      jdbc.update(
          """
          INSERT INTO investory.bank_ledger_transaction
            (statement_id, source_ordinal, booking_date, operation_date, description,
             signed_amount, balance_after)
          VALUES (?, ?, ?, ?, 'Synthetic cancelled purchase', ?, ?)
          """,
          statement,
          i + 1,
          day,
          day,
          amounts.get(i),
          balance);
      bookings.add(new Booking(checksum, account, i + 1, day, amounts.get(i), "PLN"));
    }
    jdbc.update(
        """
        INSERT INTO investory.bank_review_decision (statement_id, source_ordinal, kind)
        VALUES (?, 1, 'SPENDING'), (?, 2, 'SPENDING')
        """,
        statement,
        statement);
    jdbc.update(
        """
        INSERT INTO investory.bank_review_normalization_exclusion (statement_id, source_ordinal, reason)
        VALUES (?, 1, 'Prior owner exclusion')
        """,
        statement);
    var split =
        new BankBaselineManifest.SplitRefund(
            "cancel",
            "Synthetic refund confirmation",
            true,
            bookings.get(2),
            List.of(
                new BankBaselineManifest.RefundLeg(bookings.get(0), amounts.get(0).negate()),
                new BankBaselineManifest.RefundLeg(bookings.get(1), amounts.get(1).negate())),
            "Cancelled synthetic purchase");
    var manifest = new Manifest("synthetic-cancellation", List.of(), List.of(split));
    String base = "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/";
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(manifest)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.reconciliation.refunds[0].originals[0].current.exclusion.reason")
                .value("Prior owner exclusion"))
        .andExpect(
            jsonPath("$.reconciliation.conflicts[0]").value(containsString("manually excluded")));
    jdbc.update(
        "DELETE FROM investory.bank_review_normalization_exclusion WHERE statement_id = ?",
        statement);
    var overlapping =
        new Manifest(
            "synthetic-overlapping-cancellation",
            List.of(),
            List.of(split),
            List.of(
                new BankBaselineManifest.ReviewAction(
                    "also-mark-outside",
                    "Synthetic contradictory treatment",
                    true,
                    bookings.getFirst(),
                    null,
                    new BankBaselineManifest.BudgetAssignment(
                        null, BankSpendingReview.Treatment.OUTSIDE_BUDGET),
                    null)));
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(overlapping)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.reconciliation.conflicts[0]").value(containsString("multiple changes")));
    manifestPreview(base, manifest);
    jdbc.update(
        """
        INSERT INTO investory.bank_review_normalization_exclusion (statement_id, source_ordinal, reason)
        VALUES (?, 1, 'Prior debit A'), (?, 2, 'Prior debit B'), (?, 3, ' Prior refund  ')
        """,
        statement,
        statement,
        statement);
    var ordinary =
        new Manifest(
            "synthetic-ordinary-refund",
            List.of(),
            List.of(
                new BankBaselineManifest.SplitRefund(
                    split.id(), split.evidence(), true, split.refund(), split.allocations())));
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(ordinary)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.reconciliation.conflicts[0]").value(containsString("manually excluded")));
    jdbc.update("DELETE FROM investory.bank_review_decision WHERE statement_id = ?", statement);
    manifest =
        new Manifest(
            manifest.id(),
            List.of(),
            List.of(
                new BankBaselineManifest.SplitRefund(
                    split.id(),
                    split.evidence(),
                    false,
                    split.refund(),
                    split.allocations(),
                    split.cancellationReason())));
    jdbc.update(
        """
        INSERT INTO investory.bank_review_decision (statement_id, source_ordinal, kind)
        VALUES (?, 3, 'INCOME')
        """,
        statement);
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(manifest)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.reconciliation.conflicts[0]").value(containsString("supersession")));
    jdbc.update(
        "DELETE FROM investory.bank_review_decision WHERE statement_id = ? AND source_ordinal = 3",
        statement);
    String fingerprint = manifestPreview(base, manifest);
    String body =
        json.writeValueAsString(new BankBaselineManifestController.Apply(manifest, fingerprint));
    for (int repeat = 0; repeat < 2; repeat++) {
      mvc.perform(
              post(base + "apply")
                  .with(csrf())
                  .with(user("admin").roles("ADMIN"))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(body))
          .andExpect(status().isOk())
          .andExpect(
              jsonPath("$.reconciliation.refunds[0].cancellationReason")
                  .value("Cancelled synthetic purchase"))
          .andExpect(
              jsonPath("$.reconciliation.refunds[0].refund.current.exclusion.reason")
                  .value(" Prior refund  "))
          .andExpect(
              jsonPath("$.reconciliation.refunds[0].originals[0].current.exclusion.reason")
                  .value("Prior debit A"))
          .andExpect(
              jsonPath("$.reconciliation.refunds[0].originals[1].current.exclusion.reason")
                  .value("Prior debit B"));
    }
    var reset =
        mvc.perform(
                post("/portfolios/1/annual-bank-review/" + year + "/review")
                    .with(csrf())
                    .with(user("admin").roles("ADMIN"))
                    .param("selected", statement + ":3")
                    .param("classification", "RESET"))
            .andExpect(status().is3xxRedirection())
            .andReturn()
            .getFlashMap();
    assertThat(reset.get("bankReviewError")).asString().contains("linked normalization exclusion");
    var report =
        BankReviewEvidence.report(
            year,
            ledger.transactions(1, january, january.plusDays(2)),
            BankReviewEvidence.decisions(1, jdbc),
            ledger.accounts(1),
            Map.of());
    assertThat(report.bookings()).hasSize(3);
    assertThat(report.adjustmentAllocations()).containsKey(new EntryId(statement, 3));
    assertThat(
            jdbc.queryForList(
                "SELECT reason FROM investory.bank_review_normalization_exclusion WHERE statement_id = ? ORDER BY source_ordinal",
                String.class,
                statement))
        .containsExactly("Prior debit A", "Prior debit B", " Prior refund  ");
    var exclusions = BankReviewEvidence.normalizationExclusionIds(1, jdbc);
    assertThat(report.effectiveExclusions(exclusions)).hasSize(3);
    assertThat(report.normalizedTotals(entry -> entry.amount(), exclusions).spending()).isZero();
    assertThat(
            jdbc.queryForList(
                "SELECT signed_amount FROM investory.bank_ledger_transaction WHERE statement_id = ? ORDER BY source_ordinal",
                BigDecimal.class,
                statement))
        .containsExactlyElementsOf(amounts);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM investory.bank_review_manifest_audit WHERE manifest_id = 'synthetic-cancellation'",
                Integer.class))
        .isEqualTo(1);
  }

  @Test
  void guardedManifestAccountsForMixedRentAndCategoryCreditsExactlyOnce() throws Exception {
    int year = 2189;
    var date = LocalDate.of(year, 2, 3);
    String account = "00000000000000000000002189";
    String hash = "94".repeat(32);
    long accountId = ledger.registerAccount(1, account, "PLN");
    long statement =
        jdbc.queryForObject(
            """
            INSERT INTO investory.bank_ledger_statement
                (account_id, source_sha256, period_start, period_end, opening_balance,
                 closing_balance, transaction_count, verified_coverage)
            VALUES (?, ?, ?, ?, 0, 9017, 24, true) RETURNING id
            """,
            Long.class,
            accountId,
            hash,
            date,
            date);
    long holding =
        jdbc.queryForObject(
            """
        INSERT INTO investory.real_estate (portfolio_id, name, currency, value, acquisition_date)
        VALUES (1, 'Synthetic mixed holding', 'PLN', 30700, DATE '2024-01-01') RETURNING id
        """,
            Long.class);
    var spending = new BankSpendingReview(jdbc);
    spending.createCategory(1, "Synthetic allowance");
    long category =
        spending.categories(1).stream()
            .filter(item -> "Synthetic allowance".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .id();
    var actions = new java.util.ArrayList<BankBaselineManifest.ReviewAction>();
    var split =
        new AnnualBankCashFlows.RentalSplit(
            new BigDecimal("3800"),
            new BigDecimal("350"),
            null,
            java.time.YearMonth.of(year - 1, 12));
    BigDecimal balance = BigDecimal.ZERO;
    for (int ordinal = 1; ordinal <= 24; ordinal++) {
      var amount =
          BigDecimal.valueOf(
              switch (ordinal) {
                case 1 -> 4150;
                case 22 -> 317;
                case 23 -> 100;
                case 24 -> 50;
                default -> 220;
              });
      balance = balance.add(amount);
      jdbc.update(
          """
          INSERT INTO investory.bank_ledger_transaction
            (statement_id, source_ordinal, booking_date, operation_date, description, title,
             signed_amount, balance_after)
          VALUES (?, ?, ?, ?, 'Synthetic credit', ?, ?, ?)
          """,
          statement,
          ordinal,
          date,
          date,
          ordinal == 1
              ? "PAYMENT FOR THE APARTMENT + 100ZL PR\u0104D + 250ZL NOTARIUSZ"
              : "Synthetic credit",
          amount,
          balance);
      var booking = new Booking(hash, account, ordinal, date, amount, "PLN");
      actions.add(
          switch (ordinal) {
            case 1 ->
                new BankBaselineManifest.ReviewAction(
                    "mixed-rent",
                    "Title itemizes costs; owner confirms residual rent for December",
                    false,
                    booking,
                    Kind.MIXED_RENTAL_RECEIPT,
                    null,
                    null,
                    holding,
                    null,
                    null,
                    split);
            case 23 ->
                new BankBaselineManifest.ReviewAction(
                    "business",
                    "Business funding confirmed; detailed use unknown",
                    false,
                    booking,
                    Kind.BUSINESS_FUNDING,
                    null,
                    null,
                    null,
                    AnnualBankCashFlows.FundingPurpose.UNKNOWN);
            case 24 ->
                new BankBaselineManifest.ReviewAction(
                    "shared-cost-reimbursement",
                    "Reimburses shared rental costs",
                    false,
                    booking,
                    Kind.RENTAL_REIMBURSEMENT,
                    null,
                    null);
            default ->
                new BankBaselineManifest.ReviewAction(
                    "allowance-" + ordinal,
                    "Owner confirmed allowance reimbursement; original unknown",
                    false,
                    booking,
                    Kind.CATEGORY_REIMBURSEMENT,
                    new BankBaselineManifest.BudgetAssignment(
                        category, BankSpendingReview.Treatment.RECURRING),
                    null);
          });
    }
    String base = "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/";
    var disputed =
        new BankBaselineManifest.ReviewAction(
            "wrong-title-amount",
            "Components do not occur in title",
            false,
            actions.getFirst().booking(),
            Kind.MIXED_RENTAL_RECEIPT,
            null,
            null,
            holding,
            null,
            null,
            new AnnualBankCashFlows.RentalSplit(
                new BigDecimal("3700"), new BigDecimal("450"), null, null));
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        new Manifest(
                            "synthetic-bad-rent", List.of(), List.of(), List.of(disputed)))))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.reconciliation.conflicts[0]", containsString("immutable booking title")));
    var manifest =
        new Manifest("synthetic-mixed-and-reimbursements", List.of(), List.of(), actions);
    var fingerprint = manifestPreview(base, manifest);
    for (int attempt = 0; attempt < 2; attempt++) {
      mvc.perform(
              post(base + "apply")
                  .with(csrf())
                  .with(user("admin").roles("ADMIN"))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          new BankBaselineManifestController.Apply(manifest, fingerprint))))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.applied").value(true));
    }

    var decisions = BankReviewEvidence.decisions(1, jdbc);
    var source = ledger.transactions(1, date, date);
    var report = BankReviewEvidence.report(year, source, decisions, ledger.accounts(1), Map.of());
    assertThat(report.bookings()).hasSize(24);
    assertThat(report.needsReview()).isEmpty();
    assertThat(report.adjustmentAllocations()).isEmpty();
    assertThat(report.totals().get("PLN").cashChange()).isEqualByComparingTo("9017");
    assertThat(report.totals().get("PLN").income()).isZero();
    assertThat(report.totals().get("PLN").spending()).isEqualByComparingTo("-4717");
    assertThat(report.monthlyBreakdowns().getFirst().flows().rentalReceipts())
        .isEqualByComparingTo("3800");
    var booked =
        BankFundingReview.booked(
            report,
            decisions,
            new BankSpendingReview(jdbc).assignments(1),
            (amount, target, from, day) -> amount,
            CurrencyType.PLN);
    assertThat(booked.sharedRentalCosts()).isEqualByComparingTo("-400");
    assertThat(booked.rentalByHolding().get(holding).net()).isEqualByComparingTo("3800");
    assertThat(booked.householdSpending()).isEqualByComparingTo("-4717");
    assertThat(booked.proxy(AnnualBankCashFlows.FundingPurpose.UNKNOWN))
        .isEqualByComparingTo("100");
    assertThat(booked.unassigned()).isZero();
    var comparison =
        BankSpendingReview.monitor(
            new RetirementAnnualCostsApi.SpendingBudget(
                "Synthetic budget", List.of(), BigDecimal.ZERO, BigDecimal.ZERO),
            report,
            spending.assignments(1),
            Map.of(category, "Synthetic allowance"),
            date.withDayOfYear(1),
            date,
            12,
            true,
            true,
            AnnualBankCashFlows.Entry::amount);
    assertThat(comparison.total().actual()).isEqualByComparingTo("-4717");
    assertThat(comparison.grossActual()).isZero();
    assertThat(comparison.unassignedCount()).isZero();
    assertThat(comparison.unclassifiedCount()).isZero();
    assertThat(decisions.get(new EntryId(statement, 1)).rentalSplit()).isEqualTo(split);
    assertThat(source.getFirst().transaction().amount()).isEqualByComparingTo("4150");
    mvc.perform(get("/portfolios/1/annual-bank-review/" + year).with(user("admin").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Shared / unallocated rental costs")))
        .andExpect(content().string(containsString("Rental period: " + (year - 1) + "-12")));
    var booking = actions.getFirst().booking();
    var previousCoverage =
        new BankRentalCoverage.Item(
            holding,
            split.rentalPeriod().atDay(1),
            BankRentalCoverage.Purpose.RECEIPT,
            CurrencyType.PLN,
            split.rentAmount(),
            true,
            "Synthetic December rental evidence",
            booking);
    applyManifest(
        base,
        new Manifest(
            "synthetic-mixed-coverage",
            List.of(),
            List.of(),
            List.of(),
            List.of(new BankRentalCoverage.Action(previousCoverage, false))));
    var nextSplit =
        new AnnualBankCashFlows.RentalSplit(
            split.rentAmount(), split.reimbursementAmount(), null, java.time.YearMonth.from(date));
    var change =
        new BankBaselineManifest.ReviewAction(
            "move-rental-period",
            "Proposed rental period change",
            true,
            booking,
            Kind.MIXED_RENTAL_RECEIPT,
            null,
            null,
            holding,
            null,
            null,
            nextSplit);
    var newCoverage =
        new BankRentalCoverage.Item(
            holding,
            date.withDayOfMonth(1),
            BankRentalCoverage.Purpose.RECEIPT,
            CurrencyType.PLN,
            split.rentAmount(),
            true,
            "Synthetic new rental evidence",
            booking);
    var attempted =
        new Manifest(
            "synthetic-duplicate-mixed-coverage",
            List.of(),
            List.of(),
            List.of(change),
            List.of(new BankRentalCoverage.Action(newCoverage, false)));
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(attempted)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath(
                "$.reconciliation.conflicts[0]", containsString("invalidate existing external")))
        .andExpect(jsonPath("$.reconciliation.conflicts[1]", containsString("already linked")));
  }

  @Test
  void auditedOffAccountTravelDoesNotRequireOrCreateAnAccount() throws Exception {
    int firstYear = 2186;
    var amounts = List.of("25000", "20000", "20000");
    var actions = new java.util.ArrayList<BankAnnualExtraEstimate.Action>();
    for (int i = 0; i < amounts.size(); i++) {
      actions.add(
          new BankAnnualExtraEstimate.Action(
              new BankAnnualExtraEstimate.Item(
                  firstYear + i,
                  null,
                  new BigDecimal(amounts.get(i)),
                  "Synthetic off-account evidence"),
              false));
    }
    var accounts = ledger.accounts(1);
    applyManifest(
        "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/",
        new Manifest(
            "synthetic-off-account-travel", List.of(), List.of(), List.of(), List.of(), actions));
    for (var action : actions) {
      var item = action.item();
      assertThat(BankAnnualExtraEstimate.read(jdbc, 1, item.year(), Map.of(1L, 366), List.of()))
          .contains(new BankAnnualExtraEstimate.Observation(item, false));
    }
    assertThat(ledger.accounts(1)).isEqualTo(accounts);
  }

  @Test
  void annualTravelEvidenceIsSuppressedWhenItsRegisteredSourceIsImported() throws Exception {
    int year = 2185;
    var date = LocalDate.of(year, 5, 3);
    long account = ledger.registerAccount(1, "00000000000000000000002085", "PLN");
    var item =
        new BankAnnualExtraEstimate.Item(
            year, account, new BigDecimal("3750"), "Synthetic annual travel estimate");
    var manifest =
        new Manifest(
            "synthetic-annual-travel",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new BankAnnualExtraEstimate.Action(item, false)));
    String base = "/api/v1/portfolios/1/annual-bank-review/baseline-manifests/";
    applyManifest(base, manifest);
    assertThat(BankAnnualExtraEstimate.read(jdbc, 1, year, Map.of(), List.of()).orElseThrow())
        .isEqualTo(new BankAnnualExtraEstimate.Observation(item, false));
    var offAccount =
        new BankAnnualExtraEstimate.Item(
            year,
            null,
            item.amount(),
            "Owner confirmed outside-account spending and erroneous anchor");
    var removeAnchor =
        new Manifest(
            "synthetic-travel-correct-anchor",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new BankAnnualExtraEstimate.Action(offAccount, true)));
    var sameEvidence = new BankAnnualExtraEstimate.Item(year, null, item.amount(), item.evidence());
    var unsupportedCorrection =
        new Manifest(
            "synthetic-travel-same-evidence",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new BankAnnualExtraEstimate.Action(sameEvidence, true)));
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(unsupportedCorrection)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath(
                "$.reconciliation.conflicts[0]", containsString("fresh off-account evidence")));
    applyManifest(base, removeAnchor);
    assertThat(BankAnnualExtraEstimate.read(jdbc, 1, year, Map.of(), List.of()))
        .contains(new BankAnnualExtraEstimate.Observation(offAccount, false));
    applyManifest(
        base,
        new Manifest(
            "synthetic-travel-reattach-anchor",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new BankAnnualExtraEstimate.Action(item, true))));
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_statement
            (account_id, source_sha256, period_start, period_end, opening_balance,
             closing_balance, transaction_count, verified_coverage)
        VALUES (?, ?, ?, ?, 0, 0, 0, true)
        """,
        account,
        "8".repeat(64),
        date,
        date);
    assertThat(
            BankAnnualExtraEstimate.read(
                    jdbc, 1, year, ledger.statementCoverage(1, date, date), List.of())
                .orElseThrow())
        .isEqualTo(new BankAnnualExtraEstimate.Observation(item, true));
    var coveredCorrection =
        new Manifest(
            "synthetic-travel-covered-anchor",
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new BankAnnualExtraEstimate.Action(offAccount, true)));
    mvc.perform(
            post(base + "dry-run")
                .with(csrf())
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(coveredCorrection)))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath(
                "$.reconciliation.conflicts[0]", containsString("verified coverage or bookings")));
  }

  private String manifestPreview(String base, Manifest manifest) throws Exception {
    var response =
        mvc.perform(
                post(base + "dry-run")
                    .with(csrf())
                    .with(user("admin").roles("ADMIN"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(manifest)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.reconciliation.conflicts").isEmpty())
            .andExpect(jsonPath("$.applied").value(false))
            .andReturn()
            .getResponse();
    return json.readTree(response.getContentAsString()).get("previewSha256").asString();
  }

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
