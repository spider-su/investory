package com.smartbox.investory.app.bank;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.FundingPurpose;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.RentalSplit;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.boot.jackson.JacksonMixin;

/** Reconciles explicitly evidenced groups without auto-matching equal amounts. */
final class BankBaselineManifest {
  private BankBaselineManifest() {}

  @JacksonMixin(Decision.class)
  interface DecisionAuditJson {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    Long estimateCoverageAccountId();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    RentalSplit rentalSplit();
  }

  static ReviewChange reconcileReviewAction(
      ReviewAction action, Current current, List<String> conflicts) {
    var decision = current.decision();
    var assignment = current.assignment();
    var normalization = action.normalization();
    var nextExclusion =
        normalization != null && normalization.excluded()
            ? new Exclusion(normalization.reason())
            : null;
    boolean changesDecision = decision != null && action.changesDecision(decision);
    boolean changesAssignment =
        action.assignment() != null
            && assignment != null
            && (!java.util.Objects.equals(action.assignment().categoryId(), assignment.categoryId())
                || action.assignment().treatment() != assignment.treatment());
    boolean changesExclusion =
        normalization != null
            && current.exclusion() != null
            && !current.exclusion().equals(nextExclusion);
    if (changesDecision && decision.kind() == Kind.COMPENSATION) {
      conflicts.add(
          action.id() + ": confirmed compensation cannot be classified one leg at a time");
    } else if (changesDecision
        && decision.estimateCoverageAccountId() != null
        && action.estimateCoverageAccountId() == null) {
      conflicts.add(
          action.id()
              + ": an anchored card top-up cannot be reclassified as an individual booking");
    } else if (changesDecision && !action.supersede()) {
      conflicts.add(action.id() + ": existing classification requires explicit supersession");
    }
    if (changesAssignment && !action.supersede()) {
      conflicts.add(action.id() + ": existing spending assignment requires explicit supersession");
    }
    if (changesExclusion && !action.supersede()) {
      conflicts.add(
          action.id() + ": existing normalization exclusion requires explicit supersession");
    }
    return new ReviewChange(new BookingChange(action.booking(), current), action);
  }

  static Reconciliation reconcile(
      List<Compensation> groups,
      Function<Booking, Current> lookup,
      Map<EntryId, Decision> decisions) {
    var groupIds = new HashSet<String>();
    var seen = new HashSet<EntryId>();
    var originals =
        decisions.values().stream()
            .flatMap(Decision::originals)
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
        }
        if (originals.contains(current.id())
            || current.decision() != null && current.decision().originals().findAny().isPresent()) {
          conflicts.add(prefix + "booking belongs to an existing adjustment");
        }
        if (current.decision() != null && current.decision().kind() == Kind.ESTIMATED_WITHDRAWAL) {
          conflicts.add(
              prefix + "replace the withdrawal estimate through an individual review action");
        }
        if (current.decision() != null && current.decision().kind().auditedAdjustment()) {
          conflicts.add(
              prefix + "replace the audited adjustment through an individual review action");
        }
      }
      boolean fullyExcluded =
          before.size() == group.bookings().size()
              && before.stream()
                  .map(BookingChange::current)
                  .allMatch(
                      current ->
                          current.exclusion() != null
                              && current.decision() == null
                              && current.assignment() == null);
      if (!group.supersede() && !fullyExcluded) {
        for (var leg : before) {
          var current = leg.current();
          if (current.decision() != null
              || current.assignment() != null
              || current.exclusion() != null) {
            conflicts.add(
                prefix
                    + "existing review; explicit supersession required for booking "
                    + leg.booking().ordinal());
          }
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

  record RefundLeg(Booking original, BigDecimal amount) {
    RefundLeg {
      if (original == null
          || amount == null
          || amount.signum() <= 0
          || amount.scale() > 12
          || amount.compareTo(original.signedAmount().abs()) > 0) {
        throw new IllegalArgumentException("Invalid refund allocation");
      }
    }
  }

  record SplitRefund(
      String id,
      String evidence,
      boolean supersede,
      Booking refund,
      List<RefundLeg> allocations,
      @JsonInclude(JsonInclude.Include.NON_NULL) String cancellationReason) {
    SplitRefund(
        String id,
        String evidence,
        boolean supersede,
        Booking refund,
        List<RefundLeg> allocations) {
      this(id, evidence, supersede, refund, allocations, null);
    }

    SplitRefund {
      if (id == null
          || !id.matches("[A-Za-z0-9._-]{1,80}")
          || evidence == null
          || evidence.isBlank()
          || evidence.length() > 500
          || refund == null
          || allocations == null
          || allocations.size() < 2
          || allocations.size() > 50) {
        throw new IllegalArgumentException("A split refund needs evidence and 2 to 50 allocations");
      }
      allocations = List.copyOf(allocations);
      if (cancellationReason != null) {
        new Normalization(true, cancellationReason);
        for (var leg : allocations) {
          var original = leg.original();
          if (original.signedAmount().signum() >= 0
              || original.bookingDate().isAfter(refund.bookingDate())
              || !original.currency().equals(refund.currency())) {
            throw new IllegalArgumentException(
                "Cancellation requires same-currency earlier debits");
          }
          if (leg.amount().compareTo(original.signedAmount().negate()) != 0) {
            throw new IllegalArgumentException("Cancellation requires full refund allocations");
          }
        }
        var total =
            allocations.stream().map(RefundLeg::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (total.compareTo(refund.signedAmount()) != 0) {
          throw new IllegalArgumentException("Cancellation requires a full balancing refund");
        }
      }
    }
  }

  record RefundChange(
      String id,
      String evidence,
      BookingChange refund,
      List<BookingChange> originals,
      Decision proposed,
      @JsonInclude(JsonInclude.Include.NON_NULL) String cancellationReason) {
    List<BookingChange> unclassifiedCancellationOriginals() {
      return cancellationReason == null
          ? List.of()
          : originals.stream()
              .filter(leg -> leg.current().exclusion() != null && leg.current().decision() == null)
              .toList();
    }

    void projectDecisions(Map<EntryId, Decision> decisions) {
      unclassifiedCancellationOriginals()
          .forEach(leg -> decisions.put(leg.current().id(), new Decision(Kind.SPENDING, null)));
      decisions.put(refund.current().id(), proposed);
    }
  }

  record BudgetAssignment(Long categoryId, BankSpendingReview.Treatment treatment) {
    BudgetAssignment {
      if (treatment == null
          || (categoryId == null && treatment == BankSpendingReview.Treatment.RECURRING)
          || (categoryId != null && categoryId <= 0)) {
        throw new IllegalArgumentException(
            "Provide a valid treatment and existing category where required");
      }
    }
  }

  record Normalization(boolean excluded, String reason) {
    Normalization {
      if ((excluded && (reason == null || reason.isBlank() || reason.length() > 500))
          || (!excluded && reason != null)) {
        throw new IllegalArgumentException(
            "An exclusion requires a reason; removing it does not take a reason");
      }
    }
  }

  record ReviewAction(
      String id,
      String evidence,
      boolean supersede,
      Booking booking,
      Kind kind,
      BudgetAssignment assignment,
      Normalization normalization,
      Long rentalAssetId,
      FundingPurpose fundingPurpose,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long estimateCoverageAccountId,
      @JsonInclude(JsonInclude.Include.NON_NULL) RentalSplit rentalSplit) {
    ReviewAction(
        String id,
        String evidence,
        boolean supersede,
        Booking booking,
        Kind kind,
        BudgetAssignment assignment,
        Normalization normalization,
        Long rentalAssetId,
        FundingPurpose fundingPurpose,
        Long estimateCoverageAccountId) {
      this(
          id,
          evidence,
          supersede,
          booking,
          kind,
          assignment,
          normalization,
          rentalAssetId,
          fundingPurpose,
          estimateCoverageAccountId,
          null);
    }

    ReviewAction(
        String id,
        String evidence,
        boolean supersede,
        Booking booking,
        Kind kind,
        BudgetAssignment assignment,
        Normalization normalization) {
      this(id, evidence, supersede, booking, kind, assignment, normalization, null, null, null);
    }

    ReviewAction(
        String id,
        String evidence,
        boolean supersede,
        Booking booking,
        Kind kind,
        BudgetAssignment assignment,
        Normalization normalization,
        Long rentalAssetId,
        FundingPurpose fundingPurpose) {
      this(
          id,
          evidence,
          supersede,
          booking,
          kind,
          assignment,
          normalization,
          rentalAssetId,
          fundingPurpose,
          null);
    }

    ReviewAction {
      if (id == null
          || !id.matches("[A-Za-z0-9._-]{1,80}")
          || evidence == null
          || evidence.isBlank()
          || evidence.length() > 500
          || booking == null
          || (kind == null ? rentalAssetId != null : !kind.acceptsRentalAsset(rentalAssetId))
          || (rentalAssetId != null && rentalAssetId <= 0)
          || (kind == Kind.BUSINESS_FUNDING) != (fundingPurpose != null)
          || (kind == Kind.MIXED_RENTAL_RECEIPT) != (rentalSplit != null)
          || (kind == Kind.CATEGORY_REIMBURSEMENT
              && (assignment == null
                  || assignment.categoryId() == null
                  || assignment.treatment() == BankSpendingReview.Treatment.OUTSIDE_BUDGET))
          || (estimateCoverageAccountId != null
              && (kind != Kind.ESTIMATED_ALLOCATION
                  || estimateCoverageAccountId <= 0
                  || assignment == null
                  || assignment.categoryId() == null
                  || assignment.treatment() != BankSpendingReview.Treatment.RECURRING))
          || (kind == null && assignment == null && normalization == null)
          || (kind != null
              && switch (kind) {
                case OWNED_TRANSFER,
                    COVERED_CARD_TOP_UP,
                    COMPENSATION,
                    RENTAL_REFUND,
                    REFUND,
                    REIMBURSEMENT,
                    REVERSAL ->
                    true;
                default -> false;
              })) {
        throw new IllegalArgumentException("Invalid individual bank review action");
      }
    }

    Decision nextDecision() {
      return new Decision(
          kind,
          null,
          List.of(),
          rentalAssetId,
          fundingPurpose,
          null,
          estimateCoverageAccountId,
          rentalSplit);
    }

    boolean changesDecision(Decision current) {
      return kind != null && !nextDecision().equals(current);
    }
  }

  record ReviewChange(BookingChange before, ReviewAction proposed) {}

  record Reconciliation(
      List<GroupChange> groups,
      List<RefundChange> refunds,
      List<ReviewChange> reviews,
      List<BankRentalCoverage.Change> externalRentalCash,
      @JsonInclude(JsonInclude.Include.NON_EMPTY)
          List<BankAnnualExtraEstimate.Change> annualTravelEstimates,
      List<String> conflicts) {
    Reconciliation {
      refunds = refunds == null ? List.of() : List.copyOf(refunds);
      reviews = reviews == null ? List.of() : List.copyOf(reviews);
      externalRentalCash = externalRentalCash == null ? List.of() : List.copyOf(externalRentalCash);
      annualTravelEstimates =
          annualTravelEstimates == null ? List.of() : List.copyOf(annualTravelEstimates);
    }

    Reconciliation(List<GroupChange> groups, List<String> conflicts) {
      this(groups, List.of(), List.of(), List.of(), List.of(), conflicts);
    }
  }

  record Manifest(
      String id,
      List<Compensation> compensations,
      List<SplitRefund> splitRefunds,
      List<ReviewAction> reviewActions,
      List<BankRentalCoverage.Action> externalRentalCash,
      @JsonInclude(JsonInclude.Include.NON_EMPTY)
          List<BankAnnualExtraEstimate.Action> annualTravelEstimates) {
    Manifest(String id, List<Compensation> compensations) {
      this(id, compensations, List.of(), List.of(), List.of(), List.of());
    }

    Manifest(String id, List<Compensation> compensations, List<SplitRefund> splitRefunds) {
      this(id, compensations, splitRefunds, List.of(), List.of(), List.of());
    }

    Manifest(
        String id,
        List<Compensation> compensations,
        List<SplitRefund> splitRefunds,
        List<ReviewAction> reviewActions) {
      this(id, compensations, splitRefunds, reviewActions, List.of(), List.of());
    }

    Manifest(
        String id,
        List<Compensation> compensations,
        List<SplitRefund> splitRefunds,
        List<ReviewAction> reviewActions,
        List<BankRentalCoverage.Action> externalRentalCash) {
      this(id, compensations, splitRefunds, reviewActions, externalRentalCash, List.of());
    }

    Manifest {
      compensations = compensations == null ? List.of() : List.copyOf(compensations);
      splitRefunds = splitRefunds == null ? List.of() : List.copyOf(splitRefunds);
      reviewActions = reviewActions == null ? List.of() : List.copyOf(reviewActions);
      externalRentalCash = externalRentalCash == null ? List.of() : List.copyOf(externalRentalCash);
      annualTravelEstimates =
          annualTravelEstimates == null ? List.of() : List.copyOf(annualTravelEstimates);
      int count =
          compensations.size()
              + splitRefunds.size()
              + reviewActions.size()
              + externalRentalCash.size()
              + annualTravelEstimates.size();
      if (id == null || !id.matches("[A-Za-z0-9._-]{1,80}") || count == 0 || count > 100) {
        throw new IllegalArgumentException("A manifest needs an ID and 1 to 100 actions");
      }
    }
  }
}
