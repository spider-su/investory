package com.smartbox.investory.retirement.api.model;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Month;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

/** Commitments are planning data, not bank evidence or verified actual spending. */
public record AnnualCostSchedule(List<Commitment> commitments) {
  public static final AnnualCostSchedule EMPTY = new AnnualCostSchedule(List.of());

  public AnnualCostSchedule {
    if (commitments == null
        || commitments.size() > 500
        || commitments.stream().anyMatch(c -> c == null))
      throw new IllegalArgumentException("Provide up to 500 valid commitments");
    commitments = List.copyOf(commitments);
    if (commitments.stream().distinct().count() != commitments.size())
      throw new IllegalArgumentException("Duplicate commitment");
  }

  public Totals month(int year, Month month) {
    var period = YearMonth.of(year, month);
    BigDecimal scheduled = BigDecimal.ZERO;
    BigDecimal manual = BigDecimal.ZERO;
    BigDecimal external = BigDecimal.ZERO;
    for (var commitment : commitments) {
      switch (commitment.frequency()) {
        case MONTHLY -> {
          if (commitment.day() <= period.lengthOfMonth())
            scheduled = scheduled.add(commitment.amount());
        }
        case WEEKLY -> {
          var first =
              period.atDay(1).with(TemporalAdjusters.nextOrSame(DayOfWeek.of(commitment.day())));
          int count = 1 + (period.lengthOfMonth() - first.getDayOfMonth()) / 7;
          scheduled = scheduled.add(commitment.amount().multiply(BigDecimal.valueOf(count)));
        }
        case MANUAL_MONTHLY -> manual = manual.add(commitment.amount());
        case EXTERNAL_MONTHLY -> external = external.add(commitment.amount());
      }
    }
    return new Totals(scheduled, manual, external);
  }

  public Totals year(int year) {
    var sum = new Totals(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
    for (Month month : Month.values()) {
      Totals part = month(year, month);
      sum =
          new Totals(
              sum.scheduled().add(part.scheduled()),
              sum.manual().add(part.manual()),
              sum.externalEstimate().add(part.externalEstimate()));
    }
    return sum;
  }

  public enum Frequency {
    MONTHLY,
    WEEKLY,
    MANUAL_MONTHLY,
    EXTERNAL_MONTHLY
  }

  public record Commitment(
      Long categoryId,
      String label,
      Frequency frequency,
      Integer day,
      BigDecimal amount,
      BigDecimal lowEstimate,
      BigDecimal highEstimate) {
    public Commitment {
      if (categoryId == null
          || categoryId <= 0
          || label == null
          || label.isBlank()
          || label.length() > 120
          || frequency == null
          || !validAmount(amount)) throw new IllegalArgumentException("Invalid commitment");
      label = label.strip();
      boolean validDay =
          switch (frequency) {
            case MONTHLY -> day != null && day >= 1 && day <= 31;
            case WEEKLY -> day != null && day >= 1 && day <= 7;
            case MANUAL_MONTHLY, EXTERNAL_MONTHLY -> day == null;
          };
      if (!validDay) throw new IllegalArgumentException("Invalid commitment day");
      if (frequency == Frequency.EXTERNAL_MONTHLY) {
        if (!validAmount(lowEstimate)
            || !validAmount(highEstimate)
            || lowEstimate.compareTo(amount) > 0
            || highEstimate.compareTo(amount) < 0)
          throw new IllegalArgumentException("External bounds must contain the estimate");
      } else if (lowEstimate != null || highEstimate != null) {
        throw new IllegalArgumentException("Only external estimates can specify bounds");
      }
    }

    private static boolean validAmount(BigDecimal value) {
      return value != null
          && value.signum() >= 0
          && value.stripTrailingZeros().scale() <= 2
          && (long) value.precision() - value.scale() <= 17;
    }
  }

  public record Totals(BigDecimal scheduled, BigDecimal manual, BigDecimal externalEstimate) {
    public BigDecimal regularCommitment() {
      return scheduled.add(manual).add(externalEstimate);
    }
  }
}
