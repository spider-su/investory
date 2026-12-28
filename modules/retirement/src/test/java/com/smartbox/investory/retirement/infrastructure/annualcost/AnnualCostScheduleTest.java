package com.smartbox.investory.retirement.infrastructure.annualcost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smartbox.investory.retirement.api.model.AnnualCostSchedule;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule.Commitment;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule.Frequency;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Month;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class AnnualCostScheduleTest {
  @Test
  void weeklyCommitmentsFollowTheCalendarAndManualAndExternalStaySeparate() {
    var schedule =
        new AnnualCostSchedule(
            List.of(
                new Commitment(
                    3L,
                    "Weekly",
                    Frequency.WEEKLY,
                    DayOfWeek.THURSDAY.getValue(),
                    new BigDecimal("100"),
                    null,
                    null),
                new Commitment(
                    3L,
                    "Manual",
                    Frequency.MANUAL_MONTHLY,
                    null,
                    new BigDecimal("200"),
                    null,
                    null),
                new Commitment(
                    3L,
                    "External",
                    Frequency.EXTERNAL_MONTHLY,
                    null,
                    new BigDecimal("50"),
                    new BigDecimal("40"),
                    new BigDecimal("60"))));

    assertThat(schedule.month(2027, Month.JANUARY).scheduled()).isEqualByComparingTo("400");
    assertThat(schedule.month(2027, Month.APRIL).scheduled()).isEqualByComparingTo("500");
    assertThat(schedule.year(2027).scheduled()).isEqualByComparingTo("5200");
    assertThat(schedule.year(2027).manual()).isEqualByComparingTo("2400");
    assertThat(schedule.year(2027).externalEstimate()).isEqualByComparingTo("600");
    assertThat(schedule.year(2027).regularCommitment()).isEqualByComparingTo("8200");
  }

  @Test
  void nonexistentMonthlyDatesDoNotSpillIntoTheNextMonth() {
    var monthly =
        new Commitment(3L, "Month end", Frequency.MONTHLY, 31, BigDecimal.TEN, null, null);
    assertThat(new AnnualCostSchedule(List.of(monthly)).month(2027, Month.FEBRUARY).scheduled())
        .isZero();
  }

  @Test
  void externalBoundsMustContainTheEstimate() {
    assertThatThrownBy(
            () ->
                new Commitment(
                    3L,
                    "External",
                    Frequency.EXTERNAL_MONTHLY,
                    null,
                    BigDecimal.TEN,
                    BigDecimal.ONE,
                    BigDecimal.ONE))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void externalEstimatesCannotOptIntoBookingMatching() {
    assertThatThrownBy(
            () ->
                new Commitment(
                    3L,
                    "External estimate",
                    Frequency.EXTERNAL_MONTHLY,
                    null,
                    BigDecimal.TEN,
                    BigDecimal.ONE,
                    BigDecimal.TEN,
                    "SYNTHETIC PAYMENT"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void savedSchedulesRoundTripOptInWithoutOptingOldRowsIn() {
    var mapper = new ObjectMapper();
    var legacy =
        mapper.readValue(
            """
            {"commitments":[{"categoryId":3,"label":"Legacy","frequency":"MONTHLY","day":8,"amount":10}]}
            """,
            AnnualCostSchedule.class);
    assertThat(legacy.commitments().getFirst().bookingTitle()).isNull();

    var optedIn =
        new AnnualCostSchedule(
            List.of(
                new Commitment(
                    3L,
                    "Scheduled",
                    Frequency.MONTHLY,
                    8,
                    BigDecimal.TEN,
                    null,
                    null,
                    "SYNTHETIC PAYMENT")));
    assertThat(mapper.readValue(mapper.writeValueAsString(optedIn), AnnualCostSchedule.class))
        .isEqualTo(optedIn);
  }
}
