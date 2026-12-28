package com.smartbox.investory.profile.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class AnnualBankCashFlows {
  private static final int TRANSFER_MATCH_DAYS = 3;

  private static final Comparator<Entry> BOOKING_ORDER =
      Comparator.comparing(Entry::bookingDate)
          .thenComparingLong(entry -> entry.id().statementId())
          .thenComparingInt(entry -> entry.id().sourceOrdinal());

  private AnnualBankCashFlows() {}

  public static Report review(
      int year, Collection<Entry> source, Map<EntryId, Decision> decisions) {
    return review(year, source, decisions, Set.of());
  }

  public static Report review(
      int year,
      Collection<Entry> source,
      Map<EntryId, Decision> decisions,
      Set<String> ownedAccountsWithoutCoverage) {
    return review(year, source, decisions, ownedAccountsWithoutCoverage, Set.of(), Set.of());
  }

  public static Report review(
      int year,
      Collection<Entry> source,
      Map<EntryId, Decision> decisions,
      Set<String> ownedAccountsWithoutCoverage,
      Set<String> nonOwnedAccounts,
      Set<String> investmentAccounts) {
    var rows = source.stream().sorted(BOOKING_ORDER).toList();
    Map<EntryId, Entry> byId =
        rows.stream().collect(Collectors.toUnmodifiableMap(Entry::id, Function.identity()));
    var transferCandidates =
        rows.stream()
            .filter(entry -> eligibleTransfer(entry, decisions, nonOwnedAccounts))
            .collect(Collectors.groupingBy(entry -> TransferKey.of(entry, false)));
    var alreadyRefunded = new HashMap<EntryId, BigDecimal>();
    var accountsWithBookings =
        rows.stream()
            .filter(entry -> entry.bookingDate().getYear() == year)
            .map(Entry::account)
            .collect(Collectors.toSet());
    var totals = new TreeMap<String, Totals>();
    var needsReview = new ArrayList<EntryId>();
    var bookings = new ArrayList<ClassifiedBooking>();
    var adjustmentOriginals = new HashMap<EntryId, EntryId>();
    for (Entry entry : rows) {
      Kind kind =
          kind(
              entry,
              decisions,
              byId,
              transferCandidates,
              alreadyRefunded,
              ownedAccountsWithoutCoverage,
              accountsWithBookings,
              nonOwnedAccounts,
              investmentAccounts);
      if (kind == Kind.REFUND || kind == Kind.REIMBURSEMENT || kind == Kind.REVERSAL) {
        adjustmentOriginals.put(entry.id(), decisions.get(entry.id()).related());
      }
      if (entry.bookingDate().getYear() == year) {
        bookings.add(new ClassifiedBooking(entry, kind));
        totals.compute(
            entry.currency(),
            (currency, current) ->
                (current == null ? Totals.ZERO : current).record(entry.amount(), kind));
        if (kind == Kind.REVIEW) {
          needsReview.add(entry.id());
        }
      }
    }
    return new Report(totals, needsReview, bookings, adjustmentOriginals);
  }

  private static Kind kind(
      Entry current,
      Map<EntryId, Decision> decisions,
      Map<EntryId, Entry> byId,
      Map<TransferKey, List<Entry>> candidates,
      Map<EntryId, BigDecimal> alreadyRefunded,
      Set<String> ownedAccountsWithoutCoverage,
      Set<String> accountsWithBookings,
      Set<String> nonOwnedAccounts,
      Set<String> investmentAccounts) {
    Decision decision = decisions.get(current.id());
    if (eligibleTransfer(current, decisions, nonOwnedAccounts)) {
      var matches = matches(current, candidates);
      if (matches.size() == 1 && matches(matches.getFirst(), candidates).size() == 1) {
        return Kind.OWNED_TRANSFER;
      }
      if (current.amount().signum() < 0
          && investmentAccounts.contains(current.counterpartyAccount())) {
        return Kind.INVESTMENT_FUNDING;
      }
      if (decision != null
          && matches.isEmpty()
          && ownedAccountsWithoutCoverage.contains(current.counterpartyAccount())
          && !accountsWithBookings.contains(current.counterpartyAccount())) {
        return Kind.ESTIMATED_ALLOCATION;
      }
    }
    if (decision == null) {
      return Kind.REVIEW;
    }
    return switch (decision.kind()) {
      case INCOME -> current.amount().signum() > 0 ? Kind.INCOME : Kind.REVIEW;
      case SPENDING -> current.amount().signum() < 0 ? Kind.SPENDING : Kind.REVIEW;
      case TAX, EXCEPTIONAL, INVESTMENT_FUNDING, FX_EXCHANGE ->
          current.amount().signum() != 0 ? decision.kind() : Kind.REVIEW;
      case COMPENSATION -> current.amount().signum() != 0 ? Kind.COMPENSATION : Kind.REVIEW;
      case REFUND, REIMBURSEMENT, REVERSAL ->
          adjustment(current, decision, decisions, byId, alreadyRefunded);
      case OWNED_TRANSFER, REVIEW, ESTIMATED_ALLOCATION -> Kind.REVIEW;
    };
  }

  private static boolean eligibleTransfer(
      Entry entry, Map<EntryId, Decision> decisions, Set<String> nonOwnedAccounts) {
    Decision decision = decisions.get(entry.id());
    return (decision == null
            || (decision.kind() == Kind.ESTIMATED_ALLOCATION && entry.amount().signum() < 0))
        && entry.counterpartyAccount() != null
        && !entry.account().equals(entry.counterpartyAccount())
        && !nonOwnedAccounts.contains(entry.account())
        && !nonOwnedAccounts.contains(entry.counterpartyAccount())
        && entry.amount().signum() != 0;
  }

  private static List<Entry> matches(Entry entry, Map<TransferKey, List<Entry>> candidates) {
    return candidates.getOrDefault(TransferKey.of(entry, true), List.of()).stream()
        .filter(
            other ->
                Math.abs(ChronoUnit.DAYS.between(entry.bookingDate(), other.bookingDate()))
                    <= TRANSFER_MATCH_DAYS)
        .toList();
  }

  public static LocalDate transferEvidenceThrough(LocalDate through) {
    // The other leg must also be checked for competing matches.
    return through.plusDays(2L * TRANSFER_MATCH_DAYS);
  }

  private static Kind adjustment(
      Entry current,
      Decision decision,
      Map<EntryId, Decision> decisions,
      Map<EntryId, Entry> byId,
      Map<EntryId, BigDecimal> alreadyRefunded) {
    if (decision.related() == null || current.amount().signum() <= 0) {
      return Kind.REVIEW;
    }
    Entry original = byId.get(decision.related());
    Decision originalDecision = decisions.get(decision.related());
    if (original == null
        || originalDecision == null
        || originalDecision.kind() != Kind.SPENDING
        || original.amount().signum() >= 0
        || !original.currency().equals(current.currency())
        || original.bookingDate().isAfter(current.bookingDate())) {
      return Kind.REVIEW;
    }
    BigDecimal originalCost = original.amount().negate();
    BigDecimal combined =
        alreadyRefunded.getOrDefault(original.id(), BigDecimal.ZERO).add(current.amount());
    if (combined.compareTo(originalCost) > 0
        || (decision.kind() == Kind.REVERSAL && current.amount().compareTo(originalCost) != 0)) {
      return Kind.REVIEW;
    }
    alreadyRefunded.put(original.id(), combined);
    return decision.kind();
  }

  public enum Kind {
    INCOME,
    SPENDING,
    TAX,
    EXCEPTIONAL,
    INVESTMENT_FUNDING,
    FX_EXCHANGE,
    ESTIMATED_ALLOCATION,
    REFUND,
    REIMBURSEMENT,
    REVERSAL,
    OWNED_TRANSFER,
    COMPENSATION,
    REVIEW
  }

  public record EntryId(long statementId, int sourceOrdinal) {}

  public record Entry(
      EntryId id,
      String account,
      String counterpartyAccount,
      LocalDate bookingDate,
      String currency,
      BigDecimal amount) {}

  public record Decision(Kind kind, EntryId related) {}

  public record Totals(
      BigDecimal cashChange,
      BigDecimal income,
      BigDecimal spending,
      BigDecimal estimatedSpending,
      BigDecimal tax,
      BigDecimal transfers,
      BigDecimal exceptional,
      BigDecimal investmentFunding,
      BigDecimal fxExchange,
      BigDecimal unclassifiedCash,
      BigDecimal unclassifiedCredits,
      BigDecimal unclassifiedDebits,
      int unclassifiedCount) {
    private static final Totals ZERO =
        new Totals(
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            0);

    private Totals record(BigDecimal amount, Kind kind) {
      var updatedSpending =
          switch (kind) {
            case SPENDING, REFUND, REIMBURSEMENT, REVERSAL -> spending.subtract(amount);
            default -> spending;
          };
      boolean unresolved = kind == Kind.REVIEW;
      return new Totals(
          cashChange.add(amount),
          kind == Kind.INCOME ? income.add(amount) : income,
          updatedSpending,
          kind == Kind.ESTIMATED_ALLOCATION
              ? estimatedSpending.subtract(amount)
              : estimatedSpending,
          kind == Kind.TAX ? tax.subtract(amount) : tax,
          kind == Kind.OWNED_TRANSFER || kind == Kind.COMPENSATION
              ? transfers.add(amount)
              : transfers,
          kind == Kind.EXCEPTIONAL ? exceptional.add(amount) : exceptional,
          kind == Kind.INVESTMENT_FUNDING ? investmentFunding.add(amount) : investmentFunding,
          kind == Kind.FX_EXCHANGE ? fxExchange.add(amount) : fxExchange,
          unresolved ? unclassifiedCash.add(amount) : unclassifiedCash,
          unresolved ? unclassifiedCredits.add(amount.max(BigDecimal.ZERO)) : unclassifiedCredits,
          unresolved
              ? unclassifiedDebits.add(amount.negate().max(BigDecimal.ZERO))
              : unclassifiedDebits,
          unresolved ? unclassifiedCount + 1 : unclassifiedCount);
    }
  }

  public record ClassifiedBooking(Entry entry, Kind kind) {}

  public record Report(
      Map<String, Totals> totals,
      List<EntryId> needsReview,
      List<ClassifiedBooking> bookings,
      Map<EntryId, EntryId> adjustmentOriginals) {
    public Report {
      totals = Map.copyOf(totals);
      needsReview = List.copyOf(needsReview);
      bookings = List.copyOf(bookings);
      adjustmentOriginals = Map.copyOf(adjustmentOriginals);
    }

    public Totals normalizedTotals(Function<Entry, BigDecimal> convertBooking) {
      return normalizedTotals(convertBooking, Set.of());
    }

    public Totals normalizedTotals(
        Function<Entry, BigDecimal> convertBooking, Set<EntryId> excluded) {
      var effective = effectiveExclusions(excluded);
      var result = Totals.ZERO;
      for (var booking : bookings) {
        if (!effective.contains(booking.entry().id())) {
          result = result.record(convertBooking.apply(booking.entry()), booking.kind());
        }
      }
      return result;
    }

    /** Expands manual selections from any source year, returning only this report's bookings. */
    public Set<EntryId> effectiveExclusions(Set<EntryId> excluded) {
      if (excluded.isEmpty()) {
        return Set.of();
      }
      var excludedOriginals =
          excluded.stream()
              .map(id -> adjustmentOriginals.getOrDefault(id, id))
              .collect(Collectors.toSet());
      return bookings.stream()
          .map(booking -> booking.entry().id())
          .filter(id -> excludedOriginals.contains(adjustmentOriginals.getOrDefault(id, id)))
          .collect(Collectors.toUnmodifiableSet());
    }

    public Map<String, Breakdown> annualBreakdowns() {
      return bookings.stream()
          .collect(
              Collectors.groupingBy(
                  booking -> booking.entry().currency(),
                  TreeMap::new,
                  Collectors.collectingAndThen(Collectors.toList(), Breakdown::of)));
    }

    /** Monetary averages use 12 months; {@code unclassifiedCount} is omitted (zero). */
    public Map<String, Breakdown> averageMonthlyBreakdowns() {
      var result = new TreeMap<String, Breakdown>();
      annualBreakdowns().forEach((currency, total) -> result.put(currency, total.monthlyAverage()));
      return result;
    }

    public List<MonthlyBreakdown> monthlyBreakdowns() {
      var byMonth =
          bookings.stream()
              .collect(
                  Collectors.groupingBy(
                      booking -> YearMonth.from(booking.entry().bookingDate()),
                      TreeMap::new,
                      Collectors.groupingBy(
                          booking -> booking.entry().currency(),
                          TreeMap::new,
                          Collectors.collectingAndThen(Collectors.toList(), Breakdown::of))));
      return byMonth.entrySet().stream()
          .flatMap(
              month ->
                  month.getValue().entrySet().stream()
                      .map(
                          flow ->
                              new MonthlyBreakdown(month.getKey(), flow.getKey(), flow.getValue())))
          .toList();
    }
  }

  public record MonthlyBreakdown(YearMonth month, String currency, Breakdown flows) {}

  public record Breakdown(
      BigDecimal cashChange,
      Map<Kind, BigDecimal> byKind,
      BigDecimal unclassifiedCredits,
      BigDecimal unclassifiedDebits,
      int unclassifiedCount) {
    public Breakdown {
      byKind = Map.copyOf(byKind);
    }

    private static Breakdown of(List<ClassifiedBooking> bookings) {
      var amounts = new EnumMap<Kind, BigDecimal>(Kind.class);
      BigDecimal cash = BigDecimal.ZERO;
      BigDecimal credits = BigDecimal.ZERO;
      BigDecimal debits = BigDecimal.ZERO;
      int count = 0;
      for (var booking : bookings) {
        var amount = booking.entry().amount();
        cash = cash.add(amount);
        Kind category =
            switch (booking.kind()) {
              case REIMBURSEMENT, REVERSAL -> Kind.REFUND;
              default -> booking.kind();
            };
        amounts.merge(category, amount, BigDecimal::add);
        if (category == Kind.REVIEW) {
          credits = credits.add(amount.max(BigDecimal.ZERO));
          debits = debits.add(amount.negate().max(BigDecimal.ZERO));
          count++;
        }
      }
      return new Breakdown(cash, amounts, credits, debits, count);
    }

    private Breakdown monthlyAverage() {
      var amounts = new EnumMap<Kind, BigDecimal>(Kind.class);
      byKind.forEach((kind, amount) -> amounts.put(kind, perMonth(amount)));
      return new Breakdown(
          perMonth(cashChange),
          amounts,
          perMonth(unclassifiedCredits),
          perMonth(unclassifiedDebits),
          0);
    }

    public BigDecimal income() {
      return amount(Kind.INCOME);
    }

    public BigDecimal spendingCash() {
      return amount(Kind.SPENDING);
    }

    public BigDecimal estimatedAllocationCash() {
      return amount(Kind.ESTIMATED_ALLOCATION);
    }

    public BigDecimal refunds() {
      return amount(Kind.REFUND);
    }

    public BigDecimal taxCash() {
      return amount(Kind.TAX);
    }

    public BigDecimal transfers() {
      return amount(Kind.OWNED_TRANSFER).add(amount(Kind.COMPENSATION));
    }

    public BigDecimal exceptional() {
      return amount(Kind.EXCEPTIONAL);
    }

    public BigDecimal investmentFunding() {
      return amount(Kind.INVESTMENT_FUNDING);
    }

    public BigDecimal fxExchange() {
      return amount(Kind.FX_EXCHANGE);
    }

    public BigDecimal unclassifiedCash() {
      return amount(Kind.REVIEW);
    }

    private BigDecimal amount(Kind kind) {
      return byKind.getOrDefault(kind, BigDecimal.ZERO);
    }

    private static BigDecimal perMonth(BigDecimal amount) {
      return amount.divide(BigDecimal.valueOf(12), 2, RoundingMode.HALF_UP);
    }
  }

  private record TransferKey(
      String account, String counterparty, String currency, BigDecimal amount) {
    private static TransferKey of(Entry entry, boolean opposite) {
      return opposite
          ? new TransferKey(
              entry.counterpartyAccount(),
              entry.account(),
              entry.currency(),
              entry.amount().negate().stripTrailingZeros())
          : new TransferKey(
              entry.account(),
              entry.counterpartyAccount(),
              entry.currency(),
              entry.amount().stripTrailingZeros());
    }
  }
}
