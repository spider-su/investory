package com.smartbox.investory.app.bank;

import com.smartbox.investory.app.bank.BankSpendingReview.Assignment;
import com.smartbox.investory.app.bank.BankSpendingReview.Treatment;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.ClassifiedBooking;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule.Frequency;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.ui.retirement.simulation.SpendingComparisonReader.CommitmentMatch;
import java.math.BigDecimal;
import java.time.Month;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class AnnualCostBookingMatcher {
  private AnnualCostBookingMatcher() {}

  static List<CommitmentMatch> match(
      int year,
      CurrencyType planCurrency,
      AnnualCostSchedule schedule,
      List<ClassifiedBooking> bookings,
      Map<EntryId, String> titles,
      Map<EntryId, Assignment> assignments) {
    var byEvidence = new HashMap<Evidence, List<Entry>>();
    for (var booking : bookings) {
      var entry = booking.entry();
      var assignment = assignments.get(entry.id());
      var title = titles.get(entry.id());
      if (booking.kind() != Kind.SPENDING
          || entry.bookingDate().getYear() != year
          || entry.amount().signum() >= 0
          || assignment == null
          || assignment.categoryId() == null
          || assignment.treatment() != Treatment.RECURRING
          || title == null) continue;
      var evidence =
          new Evidence(
              assignment.categoryId(),
              title,
              entry.currency(),
              entry.amount().negate().stripTrailingZeros());
      byEvidence.computeIfAbsent(evidence, key -> new ArrayList<>()).add(entry);
    }

    var uniqueCandidates = new ArrayList<Candidate>();
    var claims = new HashMap<EntryId, Integer>();
    for (var commitment : schedule.commitments()) {
      if (commitment.bookingTitle() == null) continue;
      var evidence =
          new Evidence(
              commitment.categoryId(),
              commitment.bookingTitle(),
              (commitment.bookingCurrency() == null ? planCurrency : commitment.bookingCurrency())
                  .name(),
              (commitment.bookingAmount() == null
                      ? commitment.amount()
                      : commitment.bookingAmount())
                  .stripTrailingZeros());
      var eligible = byEvidence.get(evidence);
      if (eligible == null) continue;
      for (var month : Month.values()) {
        var period = YearMonth.of(year, month);
        if (commitment.frequency() == Frequency.MANUAL_MONTHLY) {
          recordCandidates(
              commitment,
              eligible.stream()
                  .filter(entry -> YearMonth.from(entry.bookingDate()).equals(period))
                  .toList(),
              claims,
              uniqueCandidates);
        } else {
          for (var date : commitment.scheduledDates(period)) {
            recordCandidates(
                commitment,
                eligible.stream().filter(entry -> entry.bookingDate().equals(date)).toList(),
                claims,
                uniqueCandidates);
          }
        }
      }
    }
    return uniqueCandidates.stream()
        .filter(candidate -> claims.get(candidate.id()) == 1)
        .map(Candidate::match)
        .sorted(
            Comparator.comparing(CommitmentMatch::bookingDate)
                .thenComparing(CommitmentMatch::label))
        .toList();
  }

  private static void recordCandidates(
      AnnualCostSchedule.Commitment commitment,
      List<Entry> eligible,
      Map<EntryId, Integer> claims,
      List<Candidate> uniqueCandidates) {
    // An ambiguous occurrence still claims all its candidates, blocking other matches to them.
    for (var entry : eligible) claims.merge(entry.id(), 1, Integer::sum);
    if (eligible.size() == 1) {
      var entry = eligible.getFirst();
      uniqueCandidates.add(
          new Candidate(
              entry.id(),
              new CommitmentMatch(
                  commitment.categoryId(), commitment.label(), entry.bookingDate())));
    }
  }

  private record Evidence(long categoryId, String title, String currency, BigDecimal amount) {}

  private record Candidate(EntryId id, CommitmentMatch match) {}
}
