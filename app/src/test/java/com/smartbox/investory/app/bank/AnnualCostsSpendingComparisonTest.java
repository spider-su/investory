package com.smartbox.investory.app.bank;

import static com.smartbox.investory.app.bank.BankSpendingReview.Treatment.ANNUAL_EXTRA;
import static com.smartbox.investory.app.bank.BankSpendingReview.Treatment.RECURRING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.smartbox.investory.app.bank.BankSpendingReview.Assignment;
import com.smartbox.investory.integrations.bank.BankDataProvider;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.integrations.bank.BankStatementLedger.LedgerTransaction;
import com.smartbox.investory.integrations.bank.ExternalBankTransaction;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.ClassifiedBooking;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.Group;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.SpendingBudget;
import com.smartbox.investory.retirement.api.RetirementPresentationApi;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule.Commitment;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule.Frequency;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.ui.retirement.simulation.SpendingComparisonReader.CommitmentMatch;
import com.smartbox.investory.ui.retirement.simulation.SpendingComparisonReader.Period;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;

class AnnualCostsSpendingComparisonTest {
  private static final String TITLE = "SYNTHETIC PAYMENT";

  @Test
  void cancelledLegacyBookingsEstablishObservationWithoutContributingAmounts() {
    var ledger = mock(BankStatementLedger.class);
    var jdbc = mock(JdbcTemplate.class);
    var costs = mock(RetirementAnnualCostsApi.class);
    var fx = mock(CurrencyConversion.class);
    var presentation = mock(RetirementPresentationApi.class);
    var currency = CurrencyType.PLN;
    when(ledger.accounts(1L))
        .thenReturn(List.of(new BankStatementLedger.Account(1, "synthetic", "PLN")));
    when(ledger.transactions(eq(1L), any(), any()))
        .thenReturn(
            List.of(
                ledgerBooking(1, 2027, 1, "-70"),
                ledgerBooking(2, 2027, 2, "-20"),
                ledgerBooking(3, 2027, 2, "90")));
    when(jdbc.query(
            contains("bank_review_decision"),
            ArgumentMatchers.<ResultSetExtractor<Map<EntryId, Decision>>>any(),
            eq(1L)))
        .thenReturn(
            Map.of(
                id(1), new Decision(Kind.SPENDING, null),
                id(2), new Decision(Kind.SPENDING, null),
                id(3),
                    Decision.split(
                        Kind.REFUND,
                        Map.of(id(1), new BigDecimal("70"), id(2), new BigDecimal("20")))));
    when(jdbc.query(
            contains("bank_review_normalization_exclusion"),
            ArgumentMatchers.<ResultSetExtractor<Map<EntryId, String>>>any(),
            eq(1L)))
        .thenReturn(Map.of(id(3), "Synthetic cancellation"));
    when(jdbc.query(
            contains("bank_spending_assignment"),
            ArgumentMatchers.<ResultSetExtractor<Map<EntryId, Assignment>>>any(),
            eq(1L)))
        .thenReturn(
            Map.of(
                id(1),
                new Assignment(null, ANNUAL_EXTRA, null),
                id(2),
                new Assignment(null, ANNUAL_EXTRA, null)));
    when(presentation.toDisplay(any(BigDecimal.class), eq(currency)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(costs.findSpendingBudget(1L, 1L, 2027))
        .thenReturn(
            Optional.of(
                new SpendingBudget("Saved", List.of(), new BigDecimal("120"), BigDecimal.ZERO)));
    var reader = new AnnualCostsSpendingComparison(ledger, jdbc, costs, fx, presentation);
    var february = LocalDate.of(2027, 2, 1);

    var month =
        reader
            .load(1, 1, currency, new Period(february, february.plusDays(27), 1, false))
            .orElseThrow();
    assertThat(month.hasObservations()).isTrue();
    assertThat(month.total().actual()).isZero();
    assertThat(month.householdIncome().actual()).isZero();
    assertThat(month.annualExtras().actual()).isZero();
    assertThat(month.annualExtras().remaining()).isEqualByComparingTo("120");
    assertThat(month.verifiedFrom()).isNull();
    assertThat(month.expectedAccounts()).isEqualTo(1);
    assertThat(month.fullyCoveredAccounts()).isZero();

    var march = february.plusMonths(1);
    var noMonthlyBookings =
        reader.load(1, 1, currency, new Period(march, march.plusDays(30), 1, false)).orElseThrow();
    assertThat(noMonthlyBookings.hasObservations()).isFalse();
    assertThat(noMonthlyBookings.total().actual()).isNull();
    assertThat(noMonthlyBookings.annualExtras().actual()).isZero();
    assertThat(noMonthlyBookings.annualExtras().remaining()).isEqualByComparingTo("120");
  }

  @Test
  void comparesMonthlyActualsAndAnnualExtrasCumulativeThroughTheSelectedMonth() {
    var ledger = mock(BankStatementLedger.class);
    var jdbc = mock(JdbcTemplate.class);
    var costs = mock(RetirementAnnualCostsApi.class);
    var fx = mock(CurrencyConversion.class);
    var presentation = mock(RetirementPresentationApi.class);
    var reader = new AnnualCostsSpendingComparison(ledger, jdbc, costs, fx, presentation);
    var currency = CurrencyType.PLN;
    var bookings =
        List.of(
            ledgerBooking(1, 2027, 1, "-70"),
            ledgerBooking(2, 2027, 2, "-20"),
            ledgerBooking(3, 2027, 2, "100"),
            ledgerBooking(4, 2027, 3, "-5"),
            ledgerBooking(5, 2027, 2, "-15"),
            ledgerBooking(6, 2028, 2, "5"));
    when(ledger.transactions(eq(1L), any(), any()))
        .thenAnswer(
            invocation ->
                bookings.stream()
                    .filter(
                        row -> !row.transaction().bookingDate().isAfter(invocation.getArgument(2)))
                    .toList());
    when(jdbc.query(
            contains("bank_review_decision"),
            ArgumentMatchers.<ResultSetExtractor<Map<EntryId, Decision>>>any(),
            eq(1L)))
        .thenReturn(
            Map.of(
                id(1), new Decision(Kind.SPENDING, null),
                id(2), new Decision(Kind.SPENDING, null),
                id(3), new Decision(Kind.INCOME, null),
                id(4), new Decision(Kind.SPENDING, null),
                id(5), new Decision(Kind.SPENDING, null),
                id(6), new Decision(Kind.REFUND, id(5))));
    when(jdbc.query(
            contains("bank_review_normalization_exclusion"),
            ArgumentMatchers.<ResultSetExtractor<Map<EntryId, String>>>any(),
            eq(1L)))
        .thenReturn(Map.of(id(6), "synthetic exclusion"));
    var extra = new Assignment(null, ANNUAL_EXTRA, null);
    when(jdbc.query(
            contains("bank_spending_assignment"),
            ArgumentMatchers.<ResultSetExtractor<Map<EntryId, Assignment>>>any(),
            eq(1L)))
        .thenReturn(Map.of(id(1), extra, id(2), extra, id(4), extra, id(5), extra));
    when(presentation.toDisplay(any(BigDecimal.class), eq(currency)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(fx.convertToBaseCurrency(any(BigDecimal.class), eq(currency), eq(currency), any()))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(costs.findSpendingBudget(1L, 1L, 2027))
        .thenReturn(
            Optional.of(
                new SpendingBudget("Saved", List.of(), new BigDecimal("120"), BigDecimal.ZERO)));
    var travel =
        new BankAnnualExtraEstimate.Item(2027, 2, new BigDecimal("40"), "Synthetic evidence");
    when(jdbc.query(
            contains("bank_review_annual_travel_estimate"),
            ArgumentMatchers.<RowMapper<BankAnnualExtraEstimate.Item>>any(),
            eq(1L),
            eq(2027)))
        .thenReturn(List.of(travel))
        .thenReturn(
            List.of(
                new BankAnnualExtraEstimate.Item(
                    2027, 1, new BigDecimal("40"), "Synthetic evidence")))
        .thenReturn(List.of(travel));
    var start = LocalDate.of(2027, 2, 1);

    var month =
        reader.load(1, 1, currency, new Period(start, start.plusDays(27), 1, false)).orElseThrow();

    assertThat(month.total().actual()).isEqualByComparingTo("20");
    assertThat(month.total().variance()).isEqualByComparingTo("0");
    assertThat(month.annualExtras().actual()).isEqualByComparingTo("90");
    assertThat(month.annualExtras().normalizedActual()).isEqualByComparingTo("90");
    assertThat(month.annualExtras().budget()).isEqualByComparingTo("120");
    assertThat(month.annualExtras().remaining()).isEqualByComparingTo("30");
    assertThat(month.annualExtras().through()).isEqualTo("2027-02-28");
    assertThat(month.householdIncome().actual()).isEqualByComparingTo("100");
    assertThat(month.externalAnnualEstimate()).isNull();

    var january = start.withDayOfYear(1);
    var december = LocalDate.of(2027, 12, 31);
    var ongoing =
        reader
            .load(1, 1, currency, new Period(january, december, 12, true, start.plusDays(9)))
            .orElseThrow();
    assertThat(ongoing.total().planned()).isEqualByComparingTo("120");
    assertThat(ongoing.total().actual()).isEqualByComparingTo("90");
    assertThat(ongoing.externalAnnualEstimate()).isNull();

    var fullPeriod = new Period(january, december, 12, true);
    var full = reader.load(1, 1, currency, fullPeriod).orElseThrow();
    var covered = reader.load(1, 1, currency, fullPeriod).orElseThrow();
    assertThat(full.total().actual()).isEqualByComparingTo("95");
    assertThat(full.total().variance()).isEqualByComparingTo("-25");
    assertThat(full.externalAnnualEstimate().amount()).isEqualByComparingTo("40");
    assertThat(full.externalAnnualEstimate().evidence()).isEqualTo("Synthetic evidence");
    assertThat(full.annualExtras().normalizedActual())
        .isEqualByComparingTo(full.annualExtras().actual().add(new BigDecimal("40")));
    assertThat(full.annualExtras().normalizedRemaining())
        .isEqualByComparingTo(
            full.annualExtras().budget().subtract(full.annualExtras().normalizedActual()));
    assertThat(covered.externalAnnualEstimate()).isNull();
    assertThat(covered.annualExtras().normalizedActual())
        .isEqualByComparingTo(covered.annualExtras().actual());
    assertThat(covered.total()).isEqualTo(full.total());

    var usd = CurrencyType.USD;
    when(presentation.toDisplay(any(BigDecimal.class), eq(usd)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(fx.convertToBaseCurrency(any(BigDecimal.class), eq(usd), eq(currency), any()))
        .thenAnswer(invocation -> ((BigDecimal) invocation.getArgument(0)).divide(BigDecimal.TWO));
    var converted = reader.load(1, 1, usd, fullPeriod).orElseThrow();
    assertThat(converted.externalAnnualEstimate().amount()).isEqualByComparingTo("20");
    assertThat(converted.annualExtras().normalizedActual())
        .isEqualByComparingTo(converted.annualExtras().actual().add(new BigDecimal("20")));
    when(fx.convertToBaseCurrency(travel.amount(), usd, currency, december))
        .thenThrow(
            new com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException(
                "No year-end rate"));
    var missingRate = reader.load(1, 1, usd, fullPeriod).orElseThrow();
    assertThat(missingRate.externalAnnualEstimate().evidence()).isEqualTo(travel.evidence());
    assertThat(missingRate.annualExtras().actual()).isNotNull();
    assertThat(missingRate.annualExtras().normalizedActual()).isNull();
  }

  @Test
  void exposesAMatchWithoutChangingAnyBankTotals() {
    var ledger = mock(BankStatementLedger.class);
    var jdbc = mock(JdbcTemplate.class);
    var costs = mock(RetirementAnnualCostsApi.class);
    var fx = mock(CurrencyConversion.class);
    var presentation = mock(RetirementPresentationApi.class);
    var reader = new AnnualCostsSpendingComparison(ledger, jdbc, costs, fx, presentation);
    var date = LocalDate.of(2030, 1, 8);
    var usd = CurrencyType.USD;
    var debit = BigDecimal.TEN.negate();
    var transaction =
        new ExternalBankTransaction(
            BankDataProvider.CSV,
            "synthetic",
            "1:1",
            date,
            date,
            null,
            debit,
            "USD",
            null,
            null,
            null,
            null,
            null);
    when(ledger.transactions(eq(1L), any(), any()))
        .thenReturn(List.of(new LedgerTransaction(1, 1, 1, transaction, TITLE, null, null)));
    when(ledger.statementCoverageWindows(eq(1L), any(), any())).thenReturn(List.of());
    when(jdbc.query(
            contains("bank_review_normalization_exclusion"),
            ArgumentMatchers.<ResultSetExtractor<Map<EntryId, String>>>any(),
            eq(1L)))
        .thenReturn(Map.of());
    when(jdbc.query(
            contains("bank_review_decision"),
            ArgumentMatchers.<ResultSetExtractor<Map<EntryId, Decision>>>any(),
            eq(1L)))
        .thenReturn(Map.of(id(1), new Decision(Kind.SPENDING, null)));
    when(jdbc.query(
            contains("bank_spending_assignment"),
            ArgumentMatchers.<ResultSetExtractor<Map<EntryId, Assignment>>>any(),
            eq(1L)))
        .thenReturn(Map.of(id(1), new Assignment(10L, RECURRING, null)));
    when(fx.convertToBaseCurrency(debit, usd, usd, date)).thenReturn(debit);
    when(presentation.toDisplay(any(BigDecimal.class), eq(usd)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    var groups = List.of(new Group(1L, "Utilities", BigDecimal.TEN, 0, 10L, "Utilities"));
    var budget = new SpendingBudget("Plan", groups, BigDecimal.ZERO, BigDecimal.ZERO);
    var schedule = new AnnualCostSchedule(List.of(commitment("Due", Frequency.MONTHLY, 8, TITLE)));
    var optedIn = new SpendingBudget("Plan", groups, BigDecimal.ZERO, BigDecimal.ZERO, schedule);
    when(costs.findSpendingBudget(1L, 1L, 2030))
        .thenReturn(Optional.of(budget))
        .thenReturn(Optional.of(optedIn));
    var period = new Period(date.withDayOfMonth(1), date.withDayOfMonth(31), 1, false);

    var baseline = reader.load(1, 1, usd, period).orElseThrow();
    var matched = reader.load(1, 1, usd, period).orElseThrow();

    assertThat(baseline.commitmentMatches()).isEmpty();
    assertThat(matched.commitmentMatches()).containsExactly(new CommitmentMatch(10, "Due", date));
    assertThat(matched.total().actual()).isEqualByComparingTo("10");
    assertThat(matched)
        .usingRecursiveComparison()
        .ignoringFields("commitmentMatches")
        .isEqualTo(baseline);

    var futureGroups =
        List.of(new Group(1L, "Future utilities", new BigDecimal("25"), 0, 10L, "Utilities"));
    when(costs.findSpendingBudget(1L, 1L, 2031))
        .thenReturn(
            Optional.of(
                new SpendingBudget(
                    "Future plan", futureGroups, new BigDecimal("120"), BigDecimal.ZERO)));
    var historical = reader.loadAgainstBudget(1, 1, usd, 2031, period).orElseThrow();
    assertThat(historical.rows())
        .filteredOn(row -> Long.valueOf(10).equals(row.categoryId()))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.label()).isEqualTo("Future utilities");
              assertThat(row.planned()).isEqualByComparingTo("25");
              assertThat(row.actual()).isEqualByComparingTo("10");
            });
  }

  @Test
  void matchesOnlyAnOptedInOccurrenceWithExactConfirmedBookingEvidence() {
    var schedule =
        new AnnualCostSchedule(
            List.of(
                commitment("Scheduled", Frequency.MONTHLY, 8, TITLE),
                commitment("No opt-in", Frequency.MANUAL_MONTHLY, null, null)));
    var bookings =
        List.of(
            booking(1, 8, Kind.SPENDING, "USD", "-10.00"),
            booking(2, 8, Kind.ESTIMATED_ALLOCATION, "USD", "-10"),
            booking(3, 8, Kind.SPENDING, "EUR", "-10"),
            booking(4, 9, Kind.SPENDING, "USD", "-10"),
            booking(5, 8, Kind.SPENDING, "USD", "-10.01"),
            booking(6, 8, Kind.SPENDING, "USD", "-10"),
            booking(7, 8, Kind.SPENDING, "USD", "-10"));
    var recurring = new Assignment(10L, RECURRING, null);
    var matches =
        AnnualCostBookingMatcher.match(
            2030,
            CurrencyType.USD,
            schedule,
            bookings,
            Map.of(
                id(1),
                TITLE,
                id(2),
                TITLE,
                id(3),
                TITLE,
                id(4),
                TITLE,
                id(5),
                TITLE,
                id(6),
                TITLE + " EXTRA",
                id(7),
                TITLE),
            Map.of(
                id(1),
                recurring,
                id(2),
                recurring,
                id(3),
                recurring,
                id(4),
                recurring,
                id(5),
                recurring,
                id(6),
                recurring,
                id(7),
                new Assignment(11L, RECURRING, null)));

    assertThat(matches)
        .singleElement()
        .satisfies(
            match -> {
              assertThat(match.label()).isEqualTo("Scheduled");
              assertThat(match.bookingDate()).isEqualTo(LocalDate.of(2030, 1, 8));
            });
  }

  @Test
  void leavesAmbiguityInEitherDirectionUnmatched() {
    var manual = commitment("Manual", Frequency.MANUAL_MONTHLY, null, TITLE);
    var scheduled = commitment("Scheduled", Frequency.MONTHLY, 8, TITLE);
    var first = booking(1, 8, Kind.SPENDING, "USD", "-10");
    var second = booking(2, 20, Kind.SPENDING, "USD", "-10");
    var titles = Map.of(id(1), TITLE, id(2), TITLE);
    var assignment = new Assignment(10L, RECURRING, null);
    var assignments = Map.of(id(1), assignment, id(2), assignment);

    assertThat(
            AnnualCostBookingMatcher.match(
                2030,
                CurrencyType.USD,
                new AnnualCostSchedule(List.of(manual)),
                List.of(first),
                titles,
                assignments))
        .singleElement()
        .satisfies(match -> assertThat(match.label()).isEqualTo("Manual"));
    assertThat(
            AnnualCostBookingMatcher.match(
                2030,
                CurrencyType.USD,
                new AnnualCostSchedule(List.of(manual)),
                List.of(first, second),
                titles,
                assignments))
        .isEmpty();
    assertThat(
            AnnualCostBookingMatcher.match(
                2030,
                CurrencyType.USD,
                new AnnualCostSchedule(List.of(manual, scheduled)),
                List.of(first),
                titles,
                assignments))
        .isEmpty();
    assertThat(
            AnnualCostBookingMatcher.match(
                2030,
                CurrencyType.USD,
                new AnnualCostSchedule(List.of(manual, scheduled)),
                List.of(first, second),
                titles,
                assignments))
        .isEmpty();
  }

  @Test
  void nativeBookingEvidenceRequiresItsOwnExactCurrencyAndAmount() {
    var schedule =
        new AnnualCostSchedule(
            List.of(
                new Commitment(
                    10L,
                    "Utility",
                    Frequency.MONTHLY,
                    8,
                    BigDecimal.TEN,
                    null,
                    null,
                    "Utility",
                    CurrencyType.PLN,
                    new BigDecimal("47.30"))));
    var recurring =
        new BankSpendingReview.Assignment(10L, BankSpendingReview.Treatment.RECURRING, null);
    var matches =
        AnnualCostBookingMatcher.match(
            2030,
            CurrencyType.USD,
            schedule,
            List.of(
                booking(1, 8, Kind.SPENDING, "PLN", "-47.30"),
                booking(2, 8, Kind.SPENDING, "USD", "-47.30"),
                booking(3, 8, Kind.SPENDING, "PLN", "-47.31")),
            Map.of(id(1), "Utility", id(2), "Utility", id(3), "Utility"),
            Map.of(id(1), recurring, id(2), recurring, id(3), recurring));
    assertThat(matches)
        .containsExactly(new CommitmentMatch(10, "Utility", LocalDate.of(2030, 1, 8)));
  }

  private static Commitment commitment(
      String label, Frequency frequency, Integer day, String title) {
    return new Commitment(10L, label, frequency, day, BigDecimal.TEN, null, null, title);
  }

  private static ClassifiedBooking booking(
      int ordinal, int day, Kind kind, String currency, String signedAmount) {
    return new ClassifiedBooking(
        new Entry(
            id(ordinal),
            "synthetic",
            null,
            LocalDate.of(2030, 1, day),
            currency,
            new BigDecimal(signedAmount)),
        kind);
  }

  private static EntryId id(int ordinal) {
    return new EntryId(1L, ordinal);
  }

  private static LedgerTransaction ledgerBooking(int ordinal, int year, int month, String amount) {
    var date = LocalDate.of(year, month, 8);
    return new LedgerTransaction(
        1,
        ordinal,
        1,
        new ExternalBankTransaction(
            BankDataProvider.CSV,
            "synthetic",
            "1:" + ordinal,
            date,
            date,
            null,
            new BigDecimal(amount),
            "PLN",
            null,
            null,
            null,
            null,
            null),
        null,
        null,
        null);
  }
}
