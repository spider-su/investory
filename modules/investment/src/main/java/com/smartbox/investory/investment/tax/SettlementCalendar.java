package com.smartbox.investory.investment.tax;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

/** Calendar supplied from the venue and settlement system. Holidays can differ. */
public record SettlementCalendar(
    Set<LocalDate> tradingClosures, Set<LocalDate> settlementClosures) {
  public SettlementCalendar {
    tradingClosures = Set.copyOf(tradingClosures);
    settlementClosures = Set.copyOf(settlementClosures);
  }

  public LocalDate expectedSettlement(LocalDate tradeDate, int businessDays) {
    if (businessDays < 1
        || businessDays > 10
        || weekend(tradeDate)
        || tradingClosures.contains(tradeDate))
      throw new IllegalArgumentException("Invalid trade date or settlement cycle");
    LocalDate date = tradeDate;
    for (int count = 0; count < businessDays; ) {
      date = date.plusDays(1);
      if (!weekend(date) && !settlementClosures.contains(date)) count++;
    }
    return date;
  }

  private static boolean weekend(LocalDate day) {
    return day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY;
  }
}
