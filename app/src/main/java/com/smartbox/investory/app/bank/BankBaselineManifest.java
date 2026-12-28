package com.smartbox.investory.app.bank;

import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Reconciles explicitly evidenced groups without auto-matching equal amounts. */
final class BankBaselineManifest {
  private BankBaselineManifest() {}

  static Reconciliation reconcile(
      List<Compensation> groups,
      Function<Booking, Current> lookup,
      Map<EntryId, Decision> decisions) {
    var groupIds = new HashSet<String>();
    var seen = new HashSet<EntryId>();
    var originals =
        decisions.values().stream()
            .map(Decision::related)
            .filter(id -> id != null)
            .collect(java.util.stream.Collectors.toSet());
    var conflicts = new ArrayList<String>();
    var changes = new ArrayList<GroupChange>();
    for (Compensation group : groups) {
      String prefix = group.id() + ": ";
      if (!groupIds.add(group.id())) conflicts.add(prefix + "duplicate group ID");
      var before = new ArrayList<BookingChange>();
      var currencies = new HashSet<String>();
      BigDecimal signedTotal = BigDecimal.ZERO;
      int outgoing = 0;
      int incoming = 0;
      for (Booking booking : group.bookings()) {
        signedTotal = signedTotal.add(booking.signedAmount());
        currencies.add(booking.currency());
        if (booking.signedAmount().signum() < 0) outgoing++;
        if (booking.signedAmount().signum() > 0) incoming++;
        Current current = lookup.apply(booking);
        if (current == null) {
          conflicts.add(
              prefix
                  + "booking "
                  + booking.ordinal()
                  + " does not match immutable statement evidence");
          continue;
        }
        before.add(new BookingChange(booking, current));
        if (!seen.add(current.id()))
          conflicts.add(prefix + "booking belongs to more than one group leg");
        if (current.decision() != null && current.decision().kind() == Kind.COMPENSATION) {
          conflicts.add(prefix + "booking already belongs to a confirmed compensation group");
        } else if ((current.decision() != null
                || current.assignment() != null
                || current.exclusion() != null)
            && !group.supersede()) {
          conflicts.add(
              prefix
                  + "existing review; explicit supersession required for booking "
                  + booking.ordinal());
        }
        if (originals.contains(current.id())) {
          conflicts.add(prefix + "booking is an original of an existing adjustment");
        }
      }
      if (signedTotal.signum() != 0
          || currencies.size() != 1
          || outgoing == 0
          || incoming == 0
          || (outgoing != 1 && incoming != 1)) {
        conflicts.add(
            prefix + "compensation must balance in one currency with a single leg on one side");
      }
      changes.add(
          new GroupChange(
              group.id(), group.evidence(), List.copyOf(before), signedTotal, Kind.COMPENSATION));
    }
    return new Reconciliation(List.copyOf(changes), List.copyOf(conflicts));
  }

  record Booking(
      String statementSha256,
      String account,
      int ordinal,
      LocalDate bookingDate,
      BigDecimal signedAmount,
      String currency) {
    Booking {
      if (statementSha256 == null
          || !statementSha256.matches("[a-f0-9]{64}")
          || account == null
          || account.isBlank()
          || account.length() > 128
          || ordinal < 1
          || bookingDate == null
          || bookingDate.getYear() < 1900
          || bookingDate.getYear() > 2200
          || signedAmount == null
          || signedAmount.signum() == 0
          || signedAmount.scale() > 12
          || (long) signedAmount.precision() - signedAmount.scale() > 30
          || currency == null
          || !currency.matches("[A-Z]{3}")) {
        throw new IllegalArgumentException("Invalid immutable booking identity");
      }
    }
  }

  record Compensation(String id, String evidence, boolean supersede, List<Booking> bookings) {
    Compensation {
      if (id == null
          || !id.matches("[A-Za-z0-9._-]{1,80}")
          || evidence == null
          || evidence.isBlank()
          || evidence.length() > 500
          || bookings == null
          || bookings.size() < 2
          || bookings.size() > 50
          || bookings.stream().anyMatch(booking -> booking == null)) {
        throw new IllegalArgumentException(
            "A compensation group needs an ID, evidence, and 2 to 50 bookings");
      }
      bookings = List.copyOf(bookings);
    }
  }

  record Current(
      EntryId id,
      Decision decision,
      BankSpendingReview.Assignment assignment,
      Exclusion exclusion) {}

  record Exclusion(String reason) {}

  record BookingChange(Booking booking, Current current) {}

  record GroupChange(
      String id,
      String evidence,
      List<BookingChange> before,
      BigDecimal signedTotal,
      Kind proposed) {}

  record Reconciliation(List<GroupChange> groups, List<String> conflicts) {}

  record Manifest(String id, List<Compensation> compensations) {
    Manifest {
      if (id == null
          || !id.matches("[A-Za-z0-9._-]{1,80}")
          || compensations == null
          || compensations.isEmpty()
          || compensations.size() > 100
          || compensations.stream().anyMatch(group -> group == null)) {
        throw new IllegalArgumentException(
            "A manifest needs an ID and 1 to 100 compensation groups");
      }
      compensations = List.copyOf(compensations);
    }
  }
}
