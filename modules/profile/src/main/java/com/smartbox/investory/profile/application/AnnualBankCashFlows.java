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
    var rows = source.stream().sorted(BOOKING_ORDER).toList();
    Map<EntryId, Entry> byId =
        rows.stream().collect(Collectors.toUnmodifiableMap(Entry::id, Function.identity()));
    var transferCandidates =
        rows.stream()
            .filter(entry -> eligibleTransfer(entry, decisions))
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
    for (Entry entry : rows) {
      Kind kind =
          kind(
              entry,
              decisions,
              byId,
              transferCandidates,
              alreadyRefunded,
              ownedAccountsWithoutCoverage,
              accountsWithBookings);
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
    return new Report(totals, needsReview, bookings);
  }

  private static Kind kind(
      Entry current,
      Map<EntryId, Decision> decisions,
      Map<EntryId, Entry> byId,
      Map<TransferKey, List<Entry>> candidates,
      Map<EntryId, BigDecimal> alreadyRefunded,
      Set<String> ownedAccountsWithoutCoverage,
      Set<String> accountsWithBookings) {
    Decision decision = decisions.get(current.id());
    if (eligibleTransfer(current, decisions)) {
      var matches = matches(current, candidates);
      if (matches.size() == 1 && matches(matches.getFirst(), candidates).size() == 1) {
        return Kind.OWNED_TRANSFER;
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
      case TAX -> current.amount().signum() != 0 ? Kind.TAX : Kind.REVIEW;
      case EXCEPTIONAL -> current.amount().signum() != 0 ? Kind.EXCEPTIONAL : Kind.REVIEW;
      case REFUND, REIMBURSEMENT, REVERSAL ->
          adjustment(current, decision, decisions, byId, alreadyRefunded);
      case OWNED_TRANSFER, REVIEW, ESTIMATED_ALLOCATION -> Kind.REVIEW;
    };
  }

  private static boolean eligibleTransfer(Entry entry, Map<EntryId, Decision> decisions) {
    Decision decision = decisions.get(entry.id());
    return (decision == null
            || (decision.kind() == Kind.ESTIMATED_ALLOCATION && entry.amount().signum() < 0))
        && entry.counterpartyAccount() != null
        && !entry.account().equals(entry.counterpartyAccount())
        && entry.amount().signum() != 0;
  }

  private static List<Entry> matches(Entry entry, Map<TransferKey, List<Entry>> candidates) {
    return candidates.getOrDefault(TransferKey.of(entry, true), List.of()).stream()
        .filter(
            other ->
                Math.abs(ChronoUnit.DAYS.between(entry.bookingDate(), other.bookingDate())) <= 3)
        .toList();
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
    ESTIMATED_ALLOCATION,
    REFUND,
    REIMBURSEMENT,
    REVERSAL,
    OWNED_TRANSFER,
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
      BigDecimal tax) {
    private static final Totals ZERO =
        new Totals(
            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

    private Totals record(BigDecimal amount, Kind kind) {
      return switch (kind) {
        case INCOME ->
            new Totals(
                cashChange.add(amount), income.add(amount), spending, estimatedSpending, tax);
        case SPENDING, REFUND, REIMBURSEMENT, REVERSAL ->
            new Totals(
                cashChange.add(amount), income, spending.subtract(amount), estimatedSpending, tax);
        case ESTIMATED_ALLOCATION ->
            new Totals(
                cashChange.add(amount), income, spending, estimatedSpending.subtract(amount), tax);
        case TAX ->
            new Totals(
                cashChange.add(amount), income, spending, estimatedSpending, tax.subtract(amount));
        case OWNED_TRANSFER, EXCEPTIONAL, REVIEW ->
            new Totals(cashChange.add(amount), income, spending, estimatedSpending, tax);
      };
    }
  }

  public record ClassifiedBooking(Entry entry, Kind kind) {}

  public record Report(
      Map<String, Totals> totals, List<EntryId> needsReview, List<ClassifiedBooking> bookings) {
    public Report {
      totals = Map.copyOf(totals);
      needsReview = List.copyOf(needsReview);
      bookings = List.copyOf(bookings);
    }

    public Totals normalizedTotals(Function<Entry, BigDecimal> convertBooking) {
      return normalizedTotals(convertBooking, Set.of());
    }

    public Totals normalizedTotals(
        Function<Entry, BigDecimal> convertBooking, Set<EntryId> excluded) {
      var result = Totals.ZERO;
      for (var booking : bookings) {
        if (!excluded.contains(booking.entry().id())) {
          result = result.record(convertBooking.apply(booking.entry()), booking.kind());
        }
      }
      return result;
    }

    public Map<String, Breakdown> annualBreakdowns() {
      return bookings.stream()
          .collect(
              Collectors.groupingBy(
                  booking -> booking.entry().currency(),
                  TreeMap::new,
                  Collectors.collectingAndThen(Collectors.toList(), Breakdown::of)));
    }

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

  public record Breakdown(BigDecimal cashChange, Map<Kind, BigDecimal> byKind) {
    public Breakdown {
      byKind = Map.copyOf(byKind);
    }

    private static Breakdown of(List<ClassifiedBooking> bookings) {
      var amounts = new EnumMap<Kind, BigDecimal>(Kind.class);
      BigDecimal cash = BigDecimal.ZERO;
      for (var booking : bookings) {
        var amount = booking.entry().amount();
        cash = cash.add(amount);
        Kind category =
            switch (booking.kind()) {
              case REIMBURSEMENT, REVERSAL -> Kind.REFUND;
              default -> booking.kind();
            };
        amounts.merge(category, amount, BigDecimal::add);
      }
      return new Breakdown(cash, amounts);
    }

    private Breakdown monthlyAverage() {
      var amounts = new EnumMap<Kind, BigDecimal>(Kind.class);
      byKind.forEach((kind, amount) -> amounts.put(kind, perMonth(amount)));
      return new Breakdown(perMonth(cashChange), amounts);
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
      return amount(Kind.OWNED_TRANSFER);
    }

    public BigDecimal exceptional() {
      return amount(Kind.EXCEPTIONAL);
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
