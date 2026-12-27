package com.smartbox.investory.infrastructure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smartbox.investory.app.bank.AnnualBankReviewController;
import com.smartbox.investory.app.bank.AnnualBankReviewController.ReviewFilter;
import com.smartbox.investory.app.bank.BankReviewPlanningBridge;
import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals;
import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.shared.portfolio.PortfolioContext;
import com.smartbox.investory.shared.portfolio.PortfolioContextReader;
import com.smartbox.investory.testsupport.WorkerDatabase;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.ui.ExtendedModelMap;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Proves that an empty PostgreSQL database starts from the final Flyway baseline. */
class FlywayMigrationChainIT {

  private static final WorkerDatabase DATABASE =
      MigrationTestDatabase.open("flyway_migration_chain");

  @BeforeAll
  static void migrateEmptyDatabase() {
    MigrationTestDatabase.migrate(DATABASE);
  }

  @AfterAll
  static void closeDatabase() {
    DATABASE.close();
  }

  @Test
  void closingReopenedPlanningYearAppendsSnapshotWithoutChangingFirstApproval() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement sql = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        long year;
        try (var row =
            sql.executeQuery(
                """
                INSERT INTO investory.retirement_planning_years
                  (portfolio_id, planning_year, status, state)
                VALUES (1, 2001, 'DRAFT', '{"synthetic":"draft"}')
                RETURNING id
                """)) {
          assertTrue(row.next());
          year = row.getLong(1);
        }
        String target = " WHERE id = " + year;
        sql.executeUpdate(
            "UPDATE investory.retirement_planning_years SET status = 'CLOSED',"
                + " state = '{\"synthetic\":\"first\"}'"
                + target);
        sql.executeUpdate(
            "UPDATE investory.retirement_planning_years SET status = 'DRAFT',"
                + " state = '{\"synthetic\":\"reopened\"}'"
                + target);
        sql.executeUpdate(
            "UPDATE investory.retirement_planning_years SET status = 'CLOSED',"
                + " state = '{\"synthetic\":\"second\"}'"
                + target);
        try (var rows =
            sql.executeQuery(
                """
                SELECT revision, state->>'synthetic'
                FROM investory.retirement_planning_year_revision
                WHERE planning_year_id =
                """
                    + year
                    + " ORDER BY revision")) {
          assertTrue(rows.next());
          assertEquals(1, rows.getInt(1));
          assertEquals("first", rows.getString(2));
          assertTrue(rows.next());
          assertEquals(2, rows.getInt(1));
          assertEquals("second", rows.getString(2));
          assertFalse(rows.next());
        }
      } finally {
        connection.rollback();
      }
    }
  }

  @Test
  void bankLedgerPreservesOccurrencesAndRefusesOverlappingFiles() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE)) {
      connection.setAutoCommit(false);
      try {
        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        var ledger = new BankStatementLedger(jdbc);
        long account = ledger.registerAccount(1, "00000000000000000000000000", "PLN");
        assertEquals(account, ledger.registerAccount(1, "00000000000000000000000000", "PLN"));
        assertEquals(account, ledger.accounts(1).getFirst().id());
        assertTrue(ledger.accounts(0).isEmpty());
        var start = LocalDate.of(2026, 1, 1);
        var end = LocalDate.of(2026, 1, 31);
        String csv =
            """
            #Za okres:
            2026-01-01;2026-01-31
            #Na rachunku:
            PL00 0000 0000 0000 0000 0000 0000
            #Waluta;PLN
            #Saldo pocz\u0105tkowe;50,00
            #Data operacji;#Data ksi\u0119gowania;#Opis operacji;#Kwota;#Saldo po operacji;#Numer konta;#Tytu\u0142;#Nadawca/Odbiorca
            2026-01-02;2026-01-03;Purchase;-5,00;45,00;00000000000000000000000001;Receipt;Synthetic Store
            2026-01-02;2026-01-03;Cancellation;5,00;50,00;MT00 AAAA 0000 0000 0000 0000 0000 000;;
            2026-01-02;2026-01-03;Purchase;-5,00;45,00;00000000000000000000000001;Receipt;Synthetic Store
            #Liczba operacji;3
            #Suma uzna\u0144;5,00
            #Suma obci\u0105\u017ce\u0144;-10,00
            #Saldo ko\u0144cowe;45,00
            """;
        var cp1250 = Charset.forName("windows-1250");
        var bytes = csv.getBytes(cp1250);
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ledger.importStatement(
                    1, account, csv.replace("0000 0000\n", "0000 0002\n").getBytes(cp1250)));
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ledger.importStatement(
                    1, account, csv.replace("Waluta;PLN", "Waluta;USD").getBytes(cp1250)));
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ledger.importStatement(
                    1,
                    account,
                    csv.replace("#Za okres:\n2026-01-01;2026-01-31\n", "").getBytes(cp1250)));
        long statement = ledger.importStatement(1, account, bytes);
        assertEquals(statement, ledger.importStatement(1, account, bytes));
        assertThrows(
            IllegalArgumentException.class, () -> ledger.importStatement(0, account, bytes));
        assertThrows(
            IllegalArgumentException.class,
            () -> ledger.importStatement(1, account, ("\n" + csv).getBytes(cp1250)));
        var firstBooking = ledger.transactions(1, start, end).getFirst();
        assertEquals("Receipt", firstBooking.title());
        assertEquals("Synthetic Store", firstBooking.transaction().counterpartyName());
        assertEquals(new BigDecimal("45.00"), firstBooking.balanceAfter());
        assertEquals(
            "MT00AAAA" + "0".repeat(23),
            ledger.transactions(1, start, end).get(1).transaction().counterpartyAccount());
        assertEquals(
            "MT00 AAAA 0000 0000 0000 0000 0000 000",
            ledger.transactions(1, start, end).get(1).rawCounterpartyAccount());
        jdbc.update(
            """
            INSERT INTO investory.bank_ledger_statement
                (account_id, source_sha256, period_start, period_end, opening_balance,
                 closing_balance, transaction_count)
            VALUES (?, repeat('0', 64), DATE '2026-02-01', DATE '2026-02-28', 45, 45, 0)
            """,
            account);
        assertEquals(Map.of(account, 31), ledger.statementCoverage(1, start, end.plusMonths(1)));
        assertEquals(1, ledger.statementCoverageWindows(1, start, end.plusMonths(1)).size());
        assertEquals(
            List.of("Purchase", "Cancellation", "Purchase"),
            ledger.transactions(1, start, end).stream()
                .map(row -> row.transaction().remittanceInformation())
                .toList());
        assertTrue(ledger.transactions(0, start, end).isEmpty());
        var authorization = mock(AuthorizationService.class);
        when(authorization.canReadScoped(1L, null)).thenReturn(true);
        when(authorization.canWriteScoped(1L, null)).thenReturn(true);
        PortfolioContextReader portfolios =
            id -> Optional.of(new PortfolioContext(id, CurrencyType.PLN, CurrencyType.PLN));
        var planning = mock(BankReviewPlanningBridge.class);
        var unusedApprovals = mock(IncompleteBankReviewApprovals.class);
        var review =
            new AnnualBankReviewController(
                ledger,
                jdbc,
                authorization,
                portfolios,
                (amount, target, source, date) -> amount,
                planning,
                unusedApprovals);
        var reviewModel = new ExtendedModelMap();
        var unfiltered = new ReviewFilter(null, null, null, null, null, null, null);
        review.review(1, 2026, unfiltered, null, reviewModel);
        assertEquals(Map.of(account, 31), reviewModel.getAttribute("coveredDaysByAccount"));
        assertEquals(365, reviewModel.getAttribute("daysInReviewYear"));
        var priorYear = new ExtendedModelMap();
        review.review(1, 2024, unfiltered, null, priorYear);
        assertEquals(Map.of(account, 0), priorYear.getAttribute("coveredDaysByAccount"));
        assertEquals(366, priorYear.getAttribute("daysInReviewYear"));
        var purchases = List.of(statement + ":1", statement + ":3");
        review.classify(1, 2026, purchases, "SPENDING", null, null);
        review.classify(1, 2026, List.of(statement + ":2"), "REVERSAL", statement + ":1", null);
        String totals =
            "year,currency,net_booked_cash,classified_income,net_classified_spending,estimated_spending,net_tax_paid,provisional\r\n"
                + "2026,PLN,-5.00,0,5.00,0,0,true\r\n";
        assertEquals(totals, review.export(1, 2026, null).getBody());
        String normalizedTotals = totals.replace("net_booked_cash", "net_reviewed_cash");
        assertEquals(normalizedTotals, review.exportNormalized(1, 2026, null).getBody());
        assertThrows(
            ResponseStatusException.class,
            () -> review.decideNormalization(1, 2025, purchases, true, null, null));
        review.decideNormalization(1, 2026, purchases, true, null, null);
        assertEquals(totals, review.export(1, 2026, null).getBody());
        assertTrue(
            review
                .exportNormalized(1, 2026, null)
                .getBody()
                .contains("2026,PLN,5.00,0,-5.00,0,0,true"));
        var localCurrencyReview =
            new AnnualBankReviewController(
                ledger,
                jdbc,
                authorization,
                id -> Optional.of(new PortfolioContext(id, CurrencyType.PLN, CurrencyType.USD)),
                (amount, target, source, date) ->
                    target == CurrencyType.USD ? amount.multiply(new BigDecimal("0.25")) : amount,
                planning,
                unusedApprovals);
        var core = new BigDecimal("1.00");
        var discretionary = new BigDecimal("0.25");
        localCurrencyReview.stagePlanningDraft(1, 2026, core, discretionary, true, null);
        verify(planning)
            .stage(
                1L,
                2026,
                Map.of(account, 31),
                0,
                new BigDecimal("1.2500"),
                core,
                discretionary,
                List.of(new BankStatementLedger.CoverageWindow(account, statement, start, end)));
        review.decideNormalization(1, 2026, purchases, false, null, null);
        assertEquals(
            normalizedTotals, localCurrencyReview.exportNormalized(1, 2026, null).getBody());
        var missingFx =
            new AnnualBankReviewController(
                ledger,
                jdbc,
                authorization,
                portfolios,
                (amount, target, source, date) -> {
                  throw new CurrencyConversionUnavailableException("Missing booking rate");
                },
                planning,
                unusedApprovals);
        var unavailable =
            assertThrows(
                ResponseStatusException.class, () -> missingFx.exportNormalized(1, 2026, null));
        assertEquals(422, unavailable.getStatusCode().value());
        assertEquals(totals, missingFx.export(1, 2026, null).getBody());
        review.classify(1, 2026, purchases, "RESET", null, null);
        assertTrue(review.export(1, 2026, null).getBody().contains("2026,PLN,-5.00,0,0,0,0,true"));
        long secondary = ledger.registerAccount(1, "00000000000000000000000001", "PLN");
        review.classify(1, 2026, List.of(statement + ":3"), "ESTIMATED_ALLOCATION", null, null);
        review.classify(1, 2026, List.of(statement + ":2"), "TAX", null, null);
        assertTrue(
            review
                .exportNormalized(1, 2026, null)
                .getBody()
                .contains("2026,PLN,-5.00,0,0,5.00,-5.00,true"));
        var owner = new TestingAuthenticationToken("synthetic-reviewer", "unused");
        when(authorization.canReadScoped(1L, owner)).thenReturn(true);
        when(authorization.canWriteScoped(1L, owner)).thenReturn(true);
        var approvals =
            new IncompleteBankReviewApprovals(
                jdbc,
                new ObjectMapper(),
                authorization,
                Clock.fixed(Instant.parse("2026-07-01T00:00:00Z"), ZoneOffset.UTC));
        var approvingReview =
            new AnnualBankReviewController(
                ledger,
                jdbc,
                authorization,
                portfolios,
                (amount, target, source, date) -> amount,
                planning,
                approvals);
        long bookedStatement =
            ledger.importStatement(1, account, csv.replace("2026-", "2025-").getBytes(cp1250));
        long emptyStatement =
            ledger.importStatement(
                1,
                secondary,
                """
            #Za okres;2025-01-01;2025-01-31
            #Na rachunku;00000000000000000000000001
            #Waluta;PLN
            #Saldo pocz\u0105tkowe;50,00
            #Data operacji;#Data ksi\u0119gowania;#Opis operacji;#Kwota;#Saldo po operacji
            #Liczba operacji;0
            #Suma uzna\u0144;0,00
            #Suma obci\u0105\u017ce\u0144;0,00
            #Saldo ko\u0144cowe;50,00
            """
                    .getBytes(cp1250));
        assertThrows(
            ResponseStatusException.class,
            () -> approvingReview.approveIncomplete(1, 2025, "Missing statements", null));
        assertEquals(
            409,
            assertThrows(
                    ResponseStatusException.class,
                    () -> approvingReview.approveIncomplete(1, 2025, "Missing statements", owner))
                .getStatusCode()
                .value());
        assertEquals(
            0,
            jdbc.queryForObject(
                "SELECT count(*) FROM investory.retirement_planning_years WHERE portfolio_id=1 AND planning_year=2025",
                Integer.class));
        jdbc.update(
            """
            INSERT INTO investory.retirement_planning_years (portfolio_id, planning_year, status, state)
            VALUES (1, 2025, 'DRAFT', '{"synthetic":"unchanged"}')
            """);
        approvingReview.approveIncomplete(1, 2025, "Missing statements", owner);
        var first = approvals.history(1, 2025, owner).getFirst();
        assertEquals("Missing statements", first.reason());
        assertEquals("synthetic-reviewer", first.approvedBy());
        assertEquals(31, first.evidence().coverage().get(account));
        assertEquals(List.of(bookedStatement), first.evidence().bookingStatementIds());
        assertEquals(
            List.of(
                new BankStatementLedger.CoverageWindow(
                    account, bookedStatement, start.minusYears(1), end.minusYears(1)),
                new BankStatementLedger.CoverageWindow(
                    secondary, emptyStatement, start.minusYears(1), end.minusYears(1))),
            first.evidence().coverageWindows());
        assertEquals(3, first.evidence().unresolvedBookings());
        assertEquals(
            new BigDecimal("-5.00"), first.evidence().bookedTotals().get("PLN").cashChange());
        assertTrue(approvals.history(2, 2025, owner).isEmpty());
        assertEquals(
            "unchanged",
            jdbc.queryForObject(
                "SELECT state->>'synthetic' FROM investory.retirement_planning_years WHERE portfolio_id=1 AND planning_year=2025",
                String.class));
        assertEquals(
            "DRAFT",
            jdbc.queryForObject(
                "SELECT status FROM investory.retirement_planning_years WHERE portfolio_id=1 AND planning_year=2025",
                String.class));
        approvingReview.approveIncomplete(1, 2025, "Still missing statements", owner);
        assertEquals(first, approvals.history(1, 2025, owner).getLast());
        jdbc.update(
            """
            UPDATE investory.retirement_planning_years SET status='CLOSED'
            WHERE portfolio_id=1 AND planning_year=2025
            """);
        assertEquals(
            409,
            assertThrows(
                    ResponseStatusException.class,
                    () -> approvingReview.approveIncomplete(1, 2025, "Already closed", owner))
                .getStatusCode()
                .value());
        assertEquals(2, approvals.history(1, 2025, owner).size());
        try (Statement sql = connection.createStatement()) {
          var savepoint = connection.setSavepoint();
          assertThrows(
              SQLException.class,
              () ->
                  sql.executeUpdate(
                      "UPDATE investory.bank_review_incomplete_approval SET reason = 'changed'"));
          connection.rollback(savepoint);
          assertThrows(
              SQLException.class,
              () ->
                  sql.executeUpdate(
                      "DELETE FROM investory.bank_ledger_transaction WHERE statement_id = "
                          + statement));
        }
      } finally {
        connection.rollback();
      }
    }
  }

  @Test
  void appliesEveryMigrationSuccessfully() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement()) {
      assertEquals(
          1,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.flyway_schema_history "
                  + "WHERE success AND version = '01.008' "
                  + "AND script = 'V01.008__long_term_assets.sql'"));
      assertEquals(
          1,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.flyway_schema_history "
                  + "WHERE success AND version = '01.009' "
                  + "AND script = 'V01.009__market_radar_strategist_forecasts.sql'"));
      try (ResultSet result =
          statement.executeQuery(
              "SELECT pg_get_viewdef('investory.app_v_portfolio_performance_daily'::regclass, true)")) {
        assertTrue(result.next());
        String performanceView = result.getString(1);
        assertTrue(performanceView.contains("portfolio_dates"));
        assertTrue(performanceView.contains("initialization_adjustment"));
        assertTrue(performanceView.contains("performance_flow_amount_in_portfolio_base_currency"));
      }
      try (ResultSet result =
          statement.executeQuery(
              "SELECT pg_get_viewdef('investory.app_v_portfolio_daily'::regclass, true), "
                  + "pg_get_viewdef('investory.app_v_portfolio_contribution_summary_mv'::regclass, true), "
                  + "pg_get_viewdef('investory.app_v_portfolio_kpi_summary_mv'::regclass, true)")) {
        assertTrue(result.next());
        assertTrue(result.getString(1).contains("NOT a.cash_only"));
        assertTrue(result.getString(2).contains("NOT account.cash_only"));
        assertTrue(result.getString(3).contains("NOT a.cash_only"));
      }
      var flyway = MigrationTestDatabase.flyway(DATABASE);
      flyway.validate();
      assertEquals(0, flyway.info().pending().length, "all discovered migrations applied");
    }
  }

  @Test
  void employmentPeriodsRejectOverlappingSameTypeButAllowAnotherType() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute(
            "INSERT INTO investory.employment_period(profile_id, employment_type, date_from, date_to, qualifies_as_primary_social_insurance) VALUES (1, 'UOP', '2026-01-01', '2026-06-30', true)");
        var savepoint = connection.setSavepoint();
        assertThrows(
            SQLException.class,
            () ->
                statement.execute(
                    "INSERT INTO investory.employment_period(profile_id, employment_type, date_from, date_to, qualifies_as_primary_social_insurance) VALUES (1, 'UOP', '2026-06-01', '2026-07-31', true)"));
        connection.rollback(savepoint);
        statement.execute(
            "INSERT INTO investory.employment_period(profile_id, employment_type, date_from, date_to, qualifies_as_primary_social_insurance) VALUES (1, 'JDG', '2026-06-01', '2026-07-31', false)");
        assertEquals(
            2,
            MigrationTestDatabase.singleInt(
                statement, "SELECT count(*) FROM investory.employment_period"));
      } finally {
        connection.rollback();
      }
    }
  }

  @Test
  void strategistForecastHistoryHasPreciseImmutableObservationSchema() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                """
                SELECT count(DISTINCT table_name) FILTER (WHERE table_name IN (
                         'market_radar_forecast_institution',
                         'market_radar_forecast_source',
                         'market_radar_forecast_observation')) AS tables,
                       bool_or(table_name = 'market_radar_forecast_observation'
                         AND column_name = 'target_level' AND numeric_precision = 14 AND numeric_scale = 4) AS precise_target,
                       bool_or(table_name = 'market_radar_forecast_observation'
                         AND column_name = 'supersedes_id') AS revision_link,
                       bool_or(table_name = 'market_radar_forecast_observation'
                         AND column_name = 'observed_at') AS capture_time
                FROM information_schema.columns
                WHERE table_schema = 'investory'
                """)) {
      result.next();
      assertEquals(3, result.getInt("tables"));
      assertTrue(result.getBoolean("precise_target"));
      assertTrue(result.getBoolean("revision_link"));
      assertTrue(result.getBoolean("capture_time"));
    }
  }

  @Test
  void tradeSettlementUsesNormalizedDailyPricesForCarryingValue() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT pg_get_viewdef('investory.recon_v_trade_settlement'::regclass, true)")) {
      result.next();
      String definition = result.getString(1);
      assertTrue(definition.contains("app_v_normalized_daily_price"));
      assertFalse(definition.contains("app_v_canonical_asset_daily_price"));
    }
  }

  @Test
  void accountMovementAnomaliesExcludeInternalBookkeepingFlows() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT pg_get_viewdef('investory.recon_v_account_temporal_anomaly'::regclass, true)")) {
      result.next();
      String definition = result.getString(1);
      assertTrue(definition.contains("app_v_normalized_cash_operations"));
      assertTrue(definition.contains("INTERNAL_BOOKKEEPING"));
      assertTrue(definition.contains("unexplained_equity_change"));
    }
  }

  @Test
  void percentOfParExactAndStaleCarryForwardPricesAreInformational() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT pg_get_viewdef('investory.recon_v_reconstructed_position_daily_mv'::regclass, true)")) {
      result.next();
      String definition = result.getString(1);
      assertTrue(definition.contains("EXACT_LISTING_MARKET_CLOSE%"));
      assertTrue(definition.contains("STALE_CARRY_FORWARD%"));
    }
  }

  @Test
  void overlappingSourceObservationIsAccountedForByLinkedLogicalIdentity() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute(
            "INSERT INTO investory.app_users(username,display_name) "
                + "VALUES ('c0-overlap-test','C0 overlap test')");
        statement.execute(
            "INSERT INTO investory.portfolios(name,base_currency,user_id) "
                + "SELECT 'C0 overlap test','USD',id FROM investory.app_users "
                + "WHERE username='c0-overlap-test'");
        statement.execute(
            "INSERT INTO investory.accounts(external_account_id,currency,provider,name,owner,portfolio_id) "
                + "SELECT 'c0-overlap-test','USD','XTB','C0 overlap test','test',id "
                + "FROM investory.portfolios WHERE name='C0 overlap test'");
        statement.execute(
            "INSERT INTO investory.accounts(external_account_id,currency,provider,name,owner,portfolio_id) "
                + "SELECT 'c0-overlap-other','USD','XTB','C0 other account','test',id "
                + "FROM investory.portfolios WHERE name='C0 overlap test'");

        long firstImport = insertCompletedImport(statement, "a1".repeat(32), "overlap-first.zip");
        long secondImport = insertCompletedImport(statement, "a2".repeat(32), "overlap-second.zip");
        long firstFile = insertEvidenceFile(statement, firstImport, "a1".repeat(32), "first.xlsx");
        long secondFile =
            insertEvidenceFile(statement, secondImport, "a2".repeat(32), "second.xlsx");
        long linkedRow =
            insertEvidenceRow(
                statement,
                firstImport,
                firstFile,
                "c0-overlap-test/USD_first.xlsx",
                "hash-event",
                "d".repeat(64),
                "{}");
        long overlapRow =
            insertEvidenceRow(
                statement,
                secondImport,
                secondFile,
                "c0-overlap-test/USD_second.xlsx",
                "hash-event",
                "d".repeat(64),
                "{}");
        long originalCashRow =
            insertEvidenceRow(
                statement,
                firstImport,
                firstFile,
                "c0-overlap-test/USD_first.xlsx",
                "88002602",
                "f".repeat(64),
                "{\"value\":\"old\"}");
        long correctedCashRow =
            insertEvidenceRow(
                statement,
                secondImport,
                secondFile,
                "c0-overlap-test/USD_second.xlsx",
                "88002602",
                "0".repeat(64),
                "{\"value\":\"corrected\"}");
        long otherAccountSameIdRow =
            insertEvidenceRow(
                statement,
                secondImport,
                secondFile,
                "c0-overlap-other/USD_second.xlsx",
                "88002602",
                "1".repeat(64),
                "{\"value\":\"other account\"}");
        insertEvidenceRow(
            statement,
            secondImport,
            secondFile,
            "c0-overlap-test/USD_second.xlsx",
            "unmapped-event",
            "e".repeat(64),
            "{}");

        statement.execute(
            "INSERT INTO investory.cash_operations(id,account_id,operation,amount,currency,comment,date,import_history_id,import_source_row_id) "
                + "SELECT 88002601,id,'DEPOSIT',1,'USD','C0 overlap test',now(),"
                + firstImport
                + ","
                + linkedRow
                + " FROM investory.accounts WHERE external_account_id='c0-overlap-test'");
        statement.execute(
            "INSERT INTO investory.cash_operations(id,account_id,operation,amount,currency,comment,date,import_history_id,import_source_row_id) "
                + "SELECT 88002602,id,'DIVIDEND',1,'USD','C0 corrected XTB cash row',now(),"
                + firstImport
                + ","
                + originalCashRow
                + " FROM investory.accounts WHERE external_account_id='c0-overlap-test'");

        assertEquals(
            2,
            MigrationTestDatabase.singleInt(
                statement,
                "SELECT count(*) FROM investory.recon_v_import_provenance_issues "
                    + "WHERE issue_code='ORPHAN_SOURCE_ROW' AND import_history_id="
                    + secondImport));
        assertEquals(
            0,
            MigrationTestDatabase.singleInt(
                statement,
                "SELECT count(*) FROM investory.recon_v_import_provenance_issues "
                    + "WHERE issue_code='ORPHAN_SOURCE_ROW' AND financial_row_id='"
                    + overlapRow
                    + "'"));
        assertEquals(
            0,
            MigrationTestDatabase.singleInt(
                statement,
                "SELECT count(*) FROM investory.recon_v_import_provenance_issues "
                    + "WHERE issue_code='ORPHAN_SOURCE_ROW' AND financial_row_id='"
                    + correctedCashRow
                    + "'"));
        assertEquals(
            1,
            MigrationTestDatabase.singleInt(
                statement,
                "SELECT count(*) FROM investory.recon_v_import_provenance_issues "
                    + "WHERE issue_code='ORPHAN_SOURCE_ROW' AND financial_row_id='"
                    + otherAccountSameIdRow
                    + "'"));
      } finally {
        connection.rollback();
      }
    }
  }

  private static long insertCompletedImport(Statement statement, String checksum, String fileName)
      throws Exception {
    try (ResultSet result =
        statement.executeQuery(
            "INSERT INTO investory.import_history(provider,file_name,file_sha256,started_at,finished_at,status,rows_total,rows_applied,rows_failed) VALUES ('XTB','"
                + fileName
                + "','"
                + checksum
                + "',now(),now(),'COMPLETED',1,1,0) RETURNING id")) {
      result.next();
      return result.getLong(1);
    }
  }

  private static long insertEvidenceFile(
      Statement statement, long importId, String checksum, String fileName) throws Exception {
    try (ResultSet result =
        statement.executeQuery(
            "INSERT INTO investory.import_source_files(provider,import_history_id,file_name,content_type,file_sha256,original_size,raw_payload) VALUES ('XTB',"
                + importId
                + ",'"
                + fileName
                + "','application/octet-stream','"
                + checksum
                + "',1,decode('00','hex')) RETURNING id")) {
      result.next();
      return result.getLong(1);
    }
  }

  private static long insertEvidenceRow(
      Statement statement,
      long importId,
      long fileId,
      String member,
      String sourceRecordId,
      String logicalHash,
      String rawValues)
      throws Exception {
    try (ResultSet result =
        statement.executeQuery(
            "INSERT INTO investory.import_source_rows(import_history_id,source_file_id,provider,section_name,sheet_name,archive_member_name,source_row_number,source_record_id,source_row_occurrence,logical_row_sha256,raw_values) VALUES ("
                + importId
                + ","
                + fileId
                + ",'XTB','Cash Operations','Cash Operations','"
                + member
                + "',1,'"
                + sourceRecordId
                + "',1,'"
                + logicalHash
                + "','"
                + rawValues
                + "'::jsonb) RETURNING id")) {
      result.next();
      return result.getLong(1);
    }
  }

  @Test
  void installsTemporalAnomalyContractAndParameters() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement()) {
      assertEquals(
          1,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM pg_views WHERE schemaname = 'investory' "
                  + "AND viewname = 'recon_v_temporal_anomaly'"));
      assertEquals(
          1,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.reconciliation_parameters "
                  + "WHERE parameter_name = 'reconciliation_account_unexplained_move_ratio'"));
      assertEquals(
          0,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.recon_v_temporal_anomaly " + "WHERE false"));
    }
  }

  @Test
  void temporalAnomaliesDetectStructuralPatternsWithoutCallingFlowsMarketMovement()
      throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement()) {
      statement.execute("BEGIN");
      statement.execute(
          "INSERT INTO investory.assets(id,name,symbol,ticker,ibkr,country,currency,asset_type) "
              + "VALUES (88000001,'Temporal Test Asset','TEMP.TEST','TEMP.TEST','TEMP.TEST','US','USD','EQUITY')");
      statement.execute(
          "INSERT INTO investory.asset_source_symbols(asset_id,source,source_symbol,price_currency,active,is_exact_listing,price_scale_factor) "
              + "VALUES (88000001,'TEST','TEMP.TEST','USD',true,true,1)");
      statement.execute(
          "INSERT INTO investory.asset_price_history(asset_id,price_date,source,source_symbol,source_mapping_id,price_origin,price_currency,close_price,quality_class,is_observed,is_proxy,price_scale_factor) "
              + "SELECT 88000001,v.d,'TEST','TEMP.TEST',m.id,'MARKET_DATA',v.currency,v.price,'EXACT_LISTING_MARKET_CLOSE',true,false,1 "
              + "FROM investory.asset_source_symbols m CROSS JOIN (VALUES "
              + "(DATE '2025-01-10','USD',100::numeric),(DATE '2025-01-11','PLN',10000::numeric),"
              + "(DATE '2025-01-12','USD',102::numeric),(DATE '2025-01-30','USD',204::numeric)) v(d,currency,price) "
              + "WHERE m.asset_id=88000001");
      statement.execute(
          "DELETE FROM investory.exchange_rates WHERE rate_date BETWEEN DATE '2025-01-01' AND DATE '2025-01-04' "
              + "AND ((base = 'USD' AND to_currency = 'PLN') OR (base = 'PLN' AND to_currency = 'USD'))");
      statement.execute(
          "INSERT INTO investory.exchange_rates(rate_date,base,to_currency,rate,source,method,source_rate_date) VALUES "
              + "('2025-01-01','USD','PLN',1,'TEST','OBSERVED','2025-01-01'),"
              + "('2025-01-02','USD','PLN',1.04,'TEST','OBSERVED','2025-01-02'),"
              + "('2025-01-03','USD','PLN',1.50,'TEST','OBSERVED','2025-01-03'),"
              + "('2025-01-04','USD','PLN',1.02,'TEST','OBSERVED','2025-01-04'),"
              + "('2025-01-01','PLN','USD',1,'TEST','OBSERVED','2025-01-01'),"
              + "('2025-01-02','PLN','USD',1/1.04,'TEST','OBSERVED','2025-01-02'),"
              + "('2025-01-03','PLN','USD',.60,'TEST','OBSERVED','2025-01-03'),"
              + "('2025-01-04','PLN','USD',1/1.02,'TEST','OBSERVED','2025-01-04')");
      statement.execute(
          "INSERT INTO investory.accounts(id,external_account_id,currency,provider,name,owner,portfolio_id) "
              + "VALUES (88000001,'TEMP-ACCOUNT','USD','XTB','Temporal Test Account','test',2)");
      statement.execute(
          "INSERT INTO investory.account_daily(account_id,snapshot_date,valuation_currency,equity,market_value,cash_balance,deposits) VALUES "
              + "(88000001,'2025-01-01','USD',100,100,0,0),"
              + "(88000001,'2025-01-02','USD',200,100,100,100),"
              + "(88000001,'2025-01-03','USD',300,200,100,0)");

      assertEquals(
          0,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.recon_v_temporal_anomaly "
                  + "WHERE issue_code = 'FX_EXTREME_MOVE' AND entity_key = 'USD/PLN' "
                  + "AND event_date = DATE '2025-01-02'"));
      assertEquals(
          1,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.recon_v_temporal_anomaly "
                  + "WHERE issue_code = 'FX_ISOLATED_SPIKE' AND entity_key = 'USD/PLN' "
                  + "AND event_date = DATE '2025-01-03'"));
      assertEquals(
          1,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.recon_v_temporal_anomaly "
                  + "WHERE issue_code = 'PRICE_ISOLATED_SPIKE' AND entity_key = 'TEMP.TEST'"));
      assertEquals(
          1,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.recon_v_temporal_anomaly "
                  + "WHERE issue_code = 'PRICE_CURRENCY_MISMATCH' AND entity_key = 'TEMP.TEST'"));
      assertEquals(
          0,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.recon_v_temporal_anomaly "
                  + "WHERE issue_code = 'PRICE_EXTREME_MOVE' AND event_date = DATE '2025-01-30'"));
      assertEquals(
          0,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.recon_v_temporal_anomaly "
                  + "WHERE issue_code = 'ACCOUNT_MARKET_VALUE_SPIKE' AND event_date = DATE '2025-01-02'"));
      assertEquals(
          1,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM investory.recon_v_temporal_anomaly "
                  + "WHERE issue_code = 'ACCOUNT_MARKET_VALUE_SPIKE' AND event_date = DATE '2025-01-03'"));
      statement.execute("ROLLBACK");
    }
  }

  @Test
  void marketRadarSnapshotSchemaMatchesJdbcContract() throws Exception {
    try (Connection connection = MigrationTestDatabase.connection(DATABASE);
        Statement statement = connection.createStatement()) {
      assertEquals(
          11,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM information_schema.columns "
                  + "WHERE table_schema='investory' AND table_name='market_radar_snapshot' "
                  + "AND column_name IN ('id','symbol','observed_on','state','close_price',"
                  + "'return_20d','return_60d','relative_volume_20d','distance_sma50','rsi14','reasons')"));
      assertEquals(
          1,
          MigrationTestDatabase.singleInt(
              statement,
              "SELECT count(*) FROM pg_constraint "
                  + "WHERE conrelid='investory.market_radar_snapshot'::regclass "
                  + "AND conname='uk_market_radar_snapshot_symbol_date'"));
    }
  }
}
