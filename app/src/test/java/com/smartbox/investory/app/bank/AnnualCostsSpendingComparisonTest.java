package com.smartbox.investory.app.bank;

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

class AnnualCostsSpendingComparisonTest {
  private static final String TITLE = "SYNTHETIC PAYMENT";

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
}
