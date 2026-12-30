package com.smartbox.investory.app.bank;

import com.smartbox.investory.app.bank.BankBaselineManifest.Booking;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

final class BankRentalCoverage {
  private BankRentalCoverage() {}

  enum Purpose {
    RECEIPT,
    OPERATING_COST,
    HOUSEHOLD_DRAW
  }

  record Item(
      long holdingId,
      LocalDate month,
      Purpose purpose,
      CurrencyType currency,
      BigDecimal amount,
      boolean estimated,
      String evidence,
      Booking coveredBy) {
    Item {
      if (holdingId <= 0
          || month == null
          || month.getDayOfMonth() != 1
          || month.getYear() < 1900
          || month.getYear() > 2200
          || purpose == null
          || currency == null
          || amount == null
          || amount.signum() <= 0
          || amount.scale() > 12
          || (long) amount.precision() - amount.scale() > 18
          || evidence == null
          || evidence.isBlank()
          || evidence.length() > 500) {
        throw new IllegalArgumentException("Invalid external rental cash evidence");
      }
    }

    Key key() {
      return new Key(holdingId, month, purpose, currency);
    }
  }

  record Key(long holdingId, LocalDate month, Purpose purpose, CurrencyType currency) {}

  record Action(Item item, boolean supersedeManual) {
    Action {
      if (item == null)
        throw new IllegalArgumentException("External rental cash evidence required");
    }
  }

  record Stored(Item item, EntryId bookingId) {}

  record Change(Stored before, Stored proposed, BankBaselineManifest.Current coverageEvidence) {}

  static boolean unchanged(Stored before, Stored proposed) {
    var old = before.item();
    var updated = proposed.item();
    return old.amount().compareTo(updated.amount()) == 0
        && old.estimated() == updated.estimated()
        && old.evidence().equals(updated.evidence())
        && java.util.Objects.equals(before.bookingId(), proposed.bookingId());
  }

  static boolean matches(
      Item item, Booking booking, Decision decision, BankSpendingReview.Assignment assignment) {
    if (booking == null || decision == null || !item.currency().name().equals(booking.currency())) {
      return false;
    }
    if (decision.kind() == Kind.MIXED_RENTAL_RECEIPT) {
      var split = decision.rentalSplit();
      return item.purpose() == Purpose.RECEIPT
          && split.total().compareTo(booking.signedAmount()) == 0
          && split.rentalPeriod() != null
          && item.month().equals(split.rentalPeriod().atDay(1))
          && Long.valueOf(item.holdingId()).equals(decision.rentalAssetId());
    }
    if (!item.month().equals(booking.bookingDate().withDayOfMonth(1))) {
      return false;
    }
    return switch (item.purpose()) {
      case RECEIPT ->
          booking.signedAmount().signum() > 0
              && decision.kind() == Kind.RENTAL_RECEIPT
              && Long.valueOf(item.holdingId()).equals(decision.rentalAssetId());
      case OPERATING_COST ->
          booking.signedAmount().signum() < 0
              && decision.kind() == Kind.RENTAL_COST
              && Long.valueOf(item.holdingId()).equals(decision.rentalAssetId());
      case HOUSEHOLD_DRAW ->
          booking.signedAmount().signum() < 0
              && decision.kind() == Kind.SPENDING
              && assignment != null
              && assignment.complete()
              && assignment.treatment() == BankSpendingReview.Treatment.RECURRING;
    };
  }

  static List<Stored> read(JdbcTemplate jdbc, long portfolioId, int year) {
    return read(jdbc, portfolioId, LocalDate.of(year, 1, 1), LocalDate.of(year + 1, 1, 1));
  }

  static List<Stored> readAll(JdbcTemplate jdbc, long portfolioId) {
    return read(jdbc, portfolioId, LocalDate.of(1900, 1, 1), LocalDate.of(2201, 1, 1));
  }

  private static List<Stored> read(
      JdbcTemplate jdbc, long portfolioId, LocalDate from, LocalDate throughExclusive) {
    return jdbc.query(
        """
        SELECT e.holding_id, e.cash_month, e.purpose, e.currency, e.amount, e.estimated, e.evidence,
               t.statement_id, t.source_ordinal, s.source_sha256, a.external_account_id,
               t.booking_date, t.signed_amount, a.currency AS booking_currency
        FROM investory.bank_review_external_rental_cash e
        LEFT JOIN investory.bank_ledger_transaction t
          ON t.statement_id = e.covered_statement_id AND t.source_ordinal = e.covered_source_ordinal
        LEFT JOIN investory.bank_ledger_statement s ON s.id = t.statement_id
        LEFT JOIN investory.bank_ledger_account a ON a.id = s.account_id
        WHERE e.portfolio_id = ? AND e.cash_month >= ? AND e.cash_month < ?
        ORDER BY e.cash_month, e.holding_id, e.purpose, e.currency
        """,
        (rs, n) -> {
          var statementId = rs.getObject("statement_id", Long.class);
          var bookingId =
              statementId == null ? null : new EntryId(statementId, rs.getInt("source_ordinal"));
          var booking =
              bookingId == null
                  ? null
                  : new Booking(
                      rs.getString("source_sha256"),
                      rs.getString("external_account_id"),
                      bookingId.sourceOrdinal(),
                      rs.getObject("booking_date", LocalDate.class),
                      rs.getBigDecimal("signed_amount"),
                      rs.getString("booking_currency"));
          return new Stored(
              new Item(
                  rs.getLong("holding_id"),
                  rs.getObject("cash_month", LocalDate.class),
                  Purpose.valueOf(rs.getString("purpose")),
                  CurrencyType.valueOf(rs.getString("currency")),
                  rs.getBigDecimal("amount"),
                  rs.getBoolean("estimated"),
                  rs.getString("evidence"),
                  booking),
              bookingId);
        },
        portfolioId,
        from,
        throughExclusive);
  }

  static void save(JdbcTemplate jdbc, long portfolioId, Stored proposed) {
    var item = proposed.item();
    var booking = proposed.bookingId();
    jdbc.update(
        """
        INSERT INTO investory.bank_review_external_rental_cash
          (portfolio_id, holding_id, cash_month, purpose, currency, amount, estimated, evidence,
           covered_statement_id, covered_source_ordinal)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (portfolio_id, holding_id, cash_month, purpose, currency) DO UPDATE SET
          amount = EXCLUDED.amount, estimated = EXCLUDED.estimated, evidence = EXCLUDED.evidence,
          covered_statement_id = EXCLUDED.covered_statement_id,
          covered_source_ordinal = EXCLUDED.covered_source_ordinal
        """,
        portfolioId,
        item.holdingId(),
        item.month(),
        item.purpose().name(),
        item.currency().name(),
        item.amount(),
        item.estimated(),
        item.evidence(),
        booking == null ? null : booking.statementId(),
        booking == null ? null : booking.sourceOrdinal());
  }
}
