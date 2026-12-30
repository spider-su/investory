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
    return review(
        year,
        source,
        decisions,
        ownedAccountsWithoutCoverage,
        nonOwnedAccounts,
        investmentAccounts,
        Map.of());
  }

  public enum EstimateCoverage {
    COVERED,
    UNCOVERED
  }

  public static Report review(
      int year,
      Collection<Entry> source,
      Map<EntryId, Decision> decisions,
      Set<String> ownedAccountsWithoutCoverage,
      Set<String> nonOwnedAccounts,
      Set<String> investmentAccounts,
      Map<Long, EstimateCoverage> estimateCoverage) {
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
    var automaticKinds = new HashMap<EntryId, Kind>();
    for (var entry : rows) {
      var decision = decisions.get(entry.id());
      if (decision != null
          && decision.estimateCoverageAccountId() != null
          && entry.counterpartyAccount() == null
          && entry.amount().signum() < 0
          && !nonOwnedAccounts.contains(entry.account())) {
        var destinationCoverage = estimateCoverage.get(decision.estimateCoverageAccountId());
        if (destinationCoverage != null) {
          automaticKinds.put(
              entry.id(),
              destinationCoverage == EstimateCoverage.COVERED
                  ? Kind.COVERED_CARD_TOP_UP
                  : Kind.ESTIMATED_ALLOCATION);
        }
      }
      if (!eligibleTransfer(entry, decisions, nonOwnedAccounts)) continue;
      var matches = matches(entry, transferCandidates);
      if (matches.size() == 1 && matches(matches.getFirst(), transferCandidates).size() == 1) {
        automaticKinds.put(entry.id(), Kind.OWNED_TRANSFER);
      } else if (entry.amount().signum() < 0
          && investmentAccounts.contains(entry.counterpartyAccount())) {
        automaticKinds.put(entry.id(), Kind.INVESTMENT_FUNDING);
      } else if (decision != null
          && decision.kind() == Kind.ESTIMATED_ALLOCATION
          && decision.estimateCoverageAccountId() == null
          && matches.isEmpty()
          && ownedAccountsWithoutCoverage.contains(entry.counterpartyAccount())
          && !accountsWithBookings.contains(entry.counterpartyAccount())) {
        automaticKinds.put(entry.id(), Kind.ESTIMATED_ALLOCATION);
      }
    }
    var totals = new TreeMap<String, Totals>();
    var needsReview = new ArrayList<EntryId>();
    var bookings = new ArrayList<ClassifiedBooking>();
    var adjustmentAllocations = new HashMap<EntryId, Map<EntryId, BigDecimal>>();
    for (Entry entry : rows) {
      Kind kind =
          kind(entry, decisions, byId, automaticKinds, alreadyRefunded, adjustmentAllocations);
      if (entry.bookingDate().getYear() == year) {
        var booking =
            new ClassifiedBooking(
                entry,
                kind,
                kind == Kind.MIXED_RENTAL_RECEIPT ? decisions.get(entry.id()).rentalSplit() : null);
        bookings.add(booking);
        totals.compute(
            entry.currency(),
            (currency, current) ->
                (current == null ? Totals.ZERO : current).record(booking, Entry::amount));
        if (kind == Kind.REVIEW) {
          needsReview.add(entry.id());
        }
      }
    }
    return new Report(totals, needsReview, bookings, adjustmentAllocations);
  }

  private static Kind kind(
      Entry current,
      Map<EntryId, Decision> decisions,
      Map<EntryId, Entry> byId,
      Map<EntryId, Kind> automaticKinds,
      Map<EntryId, BigDecimal> alreadyRefunded,
      Map<EntryId, Map<EntryId, BigDecimal>> adjustmentAllocations) {
    Kind automatic = automaticKinds.get(current.id());
    if (automatic != null) return automatic;
    Decision decision = decisions.get(current.id());
    if (decision == null) {
      return Kind.REVIEW;
    }
    return switch (decision.kind()) {
      case INCOME -> current.amount().signum() > 0 ? Kind.INCOME : Kind.REVIEW;
      case SPENDING -> current.amount().signum() < 0 ? Kind.SPENDING : Kind.REVIEW;
      case RENTAL_RECEIPT ->
          current.amount().signum() > 0 && decision.rentalAssetId() != null
              ? Kind.RENTAL_RECEIPT
              : Kind.REVIEW;
      case RENTAL_COST -> current.amount().signum() < 0 ? Kind.RENTAL_COST : Kind.REVIEW;
      case RENTAL_REIMBURSEMENT ->
          current.amount().signum() > 0 ? Kind.RENTAL_REIMBURSEMENT : Kind.REVIEW;
      case CATEGORY_REIMBURSEMENT ->
          current.amount().signum() != 0 ? Kind.CATEGORY_REIMBURSEMENT : Kind.REVIEW;
      case MIXED_RENTAL_RECEIPT ->
          decision.rentalSplit().total().compareTo(current.amount()) == 0
              ? Kind.MIXED_RENTAL_RECEIPT
              : Kind.REVIEW;
      case BUSINESS_FUNDING ->
          current.amount().signum() > 0 && decision.fundingPurpose() != null
              ? Kind.BUSINESS_FUNDING
              : Kind.REVIEW;
      case CASH_WITHDRAWAL -> current.amount().signum() < 0 ? Kind.CASH_WITHDRAWAL : Kind.REVIEW;
      case ESTIMATED_WITHDRAWAL ->
          current.amount().signum() < 0 ? Kind.ESTIMATED_WITHDRAWAL : Kind.REVIEW;
      case TAX, EXCEPTIONAL, INVESTMENT_FUNDING, FX_EXCHANGE ->
          current.amount().signum() != 0 ? decision.kind() : Kind.REVIEW;
      case COMPENSATION -> current.amount().signum() != 0 ? Kind.COMPENSATION : Kind.REVIEW;
      case REFUND, REIMBURSEMENT, REVERSAL ->
          adjustment(
              current,
              decision,
              decisions,
              byId,
              automaticKinds,
              alreadyRefunded,
              adjustmentAllocations);
      case OWNED_TRANSFER, COVERED_CARD_TOP_UP, REVIEW, ESTIMATED_ALLOCATION, RENTAL_REFUND ->
          Kind.REVIEW;
    };
  }

  private static boolean eligibleTransfer(
      Entry entry, Map<EntryId, Decision> decisions, Set<String> nonOwnedAccounts) {
    Decision decision = decisions.get(entry.id());
    return (decision == null
            || decision.spendingRuleId() != null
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
      Map<EntryId, Kind> automaticKinds,
      Map<EntryId, BigDecimal> alreadyRefunded,
      Map<EntryId, Map<EntryId, BigDecimal>> adjustmentAllocations) {
    if (current.amount().signum() <= 0) return Kind.REVIEW;
    var allocations =
        decision.allocations().isEmpty()
            ? decision.related() == null
                ? List.<Allocation>of()
                : List.of(new Allocation(decision.related(), current.amount()))
            : decision.allocations();
    if (allocations.isEmpty()
        || allocations.stream()
                .map(Allocation::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .compareTo(current.amount())
            != 0) {
      return Kind.REVIEW;
    }
    var accepted = new java.util.LinkedHashMap<EntryId, BigDecimal>();
    Kind originalKind = null;
    Long rentalAssetId = null;
    for (var allocation : allocations) {
      var original = byId.get(allocation.original());
      var originalDecision = decisions.get(allocation.original());
      var amount = allocation.amount();
      if (original == null
          || originalDecision == null
          || (originalDecision.kind() != Kind.SPENDING
              && originalDecision.kind() != Kind.RENTAL_COST)
          || automaticKinds.containsKey(original.id())
          || original.amount().signum() >= 0
          || !original.currency().equals(current.currency())
          || original.bookingDate().isAfter(current.bookingDate())
          || amount.signum() <= 0
          || accepted.putIfAbsent(allocation.original(), amount) != null) {
        return Kind.REVIEW;
      }
      if (originalKind == null) {
        originalKind = originalDecision.kind();
        rentalAssetId = originalDecision.rentalAssetId();
      } else if (originalKind != originalDecision.kind()
          || !java.util.Objects.equals(rentalAssetId, originalDecision.rentalAssetId())) {
        return Kind.REVIEW;
      }
      var cost = original.amount().negate();
      if (alreadyRefunded.getOrDefault(original.id(), BigDecimal.ZERO).add(amount).compareTo(cost)
              > 0
          || (decision.kind() == Kind.REVERSAL && amount.compareTo(cost) != 0)) {
        return Kind.REVIEW;
      }
    }
    accepted.forEach((id, amount) -> alreadyRefunded.merge(id, amount, BigDecimal::add));
    adjustmentAllocations.put(current.id(), java.util.Collections.unmodifiableMap(accepted));
    return originalKind == Kind.RENTAL_COST ? Kind.RENTAL_REFUND : decision.kind();
  }

  public enum Kind {
    INCOME,
    SPENDING,
    TAX,
    EXCEPTIONAL,
    INVESTMENT_FUNDING,
    FX_EXCHANGE,
    RENTAL_RECEIPT,
    RENTAL_COST,
    RENTAL_REFUND,
    RENTAL_REIMBURSEMENT,
    MIXED_RENTAL_RECEIPT,
    BUSINESS_FUNDING,
    CASH_WITHDRAWAL,
    ESTIMATED_WITHDRAWAL,
    ESTIMATED_ALLOCATION,
    REFUND,
    REIMBURSEMENT,
    CATEGORY_REIMBURSEMENT,
    REVERSAL,
    OWNED_TRANSFER,
    COVERED_CARD_TOP_UP,
    COMPENSATION,
    REVIEW;

    public boolean rental() {
      return this == RENTAL_RECEIPT || this == RENTAL_COST;
    }

    public boolean acceptsRentalAsset(Long rentalAssetId) {
      return rentalAssetId == null
          ? this != RENTAL_RECEIPT && this != MIXED_RENTAL_RECEIPT
          : rental() || this == RENTAL_REIMBURSEMENT || this == MIXED_RENTAL_RECEIPT;
    }

    public boolean auditedAdjustment() {
      return this == CATEGORY_REIMBURSEMENT
          || this == RENTAL_REIMBURSEMENT
          || this == MIXED_RENTAL_RECEIPT;
    }

    public boolean estimated() {
      return this == ESTIMATED_ALLOCATION || this == ESTIMATED_WITHDRAWAL;
    }
  }

  public record EntryId(long statementId, int sourceOrdinal) {}

  public record Entry(
      EntryId id,
      String account,
      String counterpartyAccount,
      LocalDate bookingDate,
      String currency,
      BigDecimal amount) {
    public Entry withAmount(BigDecimal amount) {
      return new Entry(id, account, counterpartyAccount, bookingDate, currency, amount);
    }
  }

  public record Allocation(EntryId original, BigDecimal amount) {}

  public record RentalSplit(
      BigDecimal rentAmount,
      BigDecimal reimbursementAmount,
      Long reimbursementAssetId,
      YearMonth rentalPeriod) {
    public RentalSplit {
      if (!validPart(rentAmount)
          || !validPart(reimbursementAmount)
          || (reimbursementAssetId != null && reimbursementAssetId <= 0)
          || (rentalPeriod != null
              && (rentalPeriod.getYear() < 1900 || rentalPeriod.getYear() > 2200))) {
        throw new IllegalArgumentException("Invalid rental component amounts, holding or period");
      }
      rentAmount = rentAmount.stripTrailingZeros();
      reimbursementAmount = reimbursementAmount.stripTrailingZeros();
    }

    private static boolean validPart(BigDecimal value) {
      return value != null
          && value.signum() > 0
          && value.scale() <= 12
          && (long) value.precision() - value.scale() <= 30;
    }

    public BigDecimal total() {
      return rentAmount.add(reimbursementAmount);
    }
  }

  public enum FundingPurpose {
    RECURRING,
    ANNUAL_EXTRA,
    CAPITAL,
    UNKNOWN
  }

  public record Decision(
      Kind kind,
      EntryId related,
      List<Allocation> allocations,
      Long rentalAssetId,
      FundingPurpose fundingPurpose,
      Long spendingRuleId,
      Long estimateCoverageAccountId,
      RentalSplit rentalSplit) {
    public Decision {
      allocations = allocations == null ? List.of() : List.copyOf(allocations);
      if (estimateCoverageAccountId != null
          && (kind != Kind.ESTIMATED_ALLOCATION || estimateCoverageAccountId <= 0)) {
        throw new IllegalArgumentException(
            "Estimate coverage account requires an allocation estimate");
      }
      if ((kind == Kind.MIXED_RENTAL_RECEIPT) != (rentalSplit != null)
          || (kind != null
              && kind.auditedAdjustment()
              && (related != null
                  || !allocations.isEmpty()
                  || spendingRuleId != null
                  || !kind.acceptsRentalAsset(rentalAssetId)))) {
        throw new IllegalArgumentException("Invalid audited bank adjustment");
      }
    }

    public Decision(
        Kind kind,
        EntryId related,
        List<Allocation> allocations,
        Long rentalAssetId,
        FundingPurpose fundingPurpose,
        Long spendingRuleId,
        Long estimateCoverageAccountId) {
      this(
          kind,
          related,
          allocations,
          rentalAssetId,
          fundingPurpose,
          spendingRuleId,
          estimateCoverageAccountId,
          null);
    }

    public Decision(
        Kind kind,
        EntryId related,
        List<Allocation> allocations,
        Long rentalAssetId,
        FundingPurpose fundingPurpose,
        Long spendingRuleId) {
      this(kind, related, allocations, rentalAssetId, fundingPurpose, spendingRuleId, null);
    }

    public Decision(Kind kind, EntryId related) {
      this(kind, related, List.of(), null, null);
    }

    public Decision(
        Kind kind,
        EntryId related,
        List<Allocation> allocations,
        Long rentalAssetId,
        FundingPurpose fundingPurpose) {
      this(kind, related, allocations, rentalAssetId, fundingPurpose, null);
    }

    public Decision(Kind kind, EntryId related, List<Allocation> allocations) {
      this(kind, related, allocations, null, null);
    }

    public static Decision rental(Kind kind, long rentalAssetId) {
      return new Decision(kind, null, List.of(), rentalAssetId, null);
    }

    public static Decision businessFunding(FundingPurpose purpose) {
      return new Decision(Kind.BUSINESS_FUNDING, null, List.of(), null, purpose);
    }

    public static Decision split(Kind kind, Map<EntryId, BigDecimal> amounts) {
      return new Decision(
          kind,
          null,
          amounts.entrySet().stream()
              .sorted(
                  Map.Entry.comparingByKey(
                      Comparator.comparingLong(EntryId::statementId)
                          .thenComparingInt(EntryId::sourceOrdinal)))
              .map(entry -> new Allocation(entry.getKey(), entry.getValue()))
              .toList());
    }

    public java.util.stream.Stream<EntryId> originals() {
      return allocations.isEmpty()
          ? java.util.stream.Stream.ofNullable(related)
          : allocations.stream().map(Allocation::original);
    }
  }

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
      int unclassifiedCount,
      BigDecimal rentalReceipts,
      BigDecimal rentalOperatingCosts,
      BigDecimal businessFunding,
      BigDecimal cashWithdrawals) {
    public Totals {
      rentalReceipts = rentalReceipts == null ? BigDecimal.ZERO : rentalReceipts;
      rentalOperatingCosts = rentalOperatingCosts == null ? BigDecimal.ZERO : rentalOperatingCosts;
      businessFunding = businessFunding == null ? BigDecimal.ZERO : businessFunding;
      cashWithdrawals = cashWithdrawals == null ? BigDecimal.ZERO : cashWithdrawals;
    }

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
            0,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO);

    private Totals record(ClassifiedBooking booking, Function<Entry, BigDecimal> convert) {
      if (booking.rentalSplit() == null) {
        return record(convert.apply(booking.entry()), booking.kind());
      }
      var amount = convert.apply(booking.entry());
      var rent = convert.apply(booking.entry().withAmount(booking.rentalSplit().rentAmount()));
      return record(rent, Kind.RENTAL_RECEIPT)
          .record(amount.subtract(rent), Kind.RENTAL_REIMBURSEMENT);
    }

    private Totals record(BigDecimal amount, Kind kind) {
      var updatedSpending =
          switch (kind) {
            case SPENDING, REFUND, REIMBURSEMENT, REVERSAL, CATEGORY_REIMBURSEMENT ->
                spending.subtract(amount);
            default -> spending;
          };
      boolean unresolved = kind == Kind.REVIEW;
      return new Totals(
          cashChange.add(amount),
          kind == Kind.INCOME ? income.add(amount) : income,
          updatedSpending,
          kind.estimated() ? estimatedSpending.subtract(amount) : estimatedSpending,
          kind == Kind.TAX ? tax.subtract(amount) : tax,
          kind == Kind.OWNED_TRANSFER
                  || kind == Kind.COMPENSATION
                  || kind == Kind.COVERED_CARD_TOP_UP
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
          unresolved ? unclassifiedCount + 1 : unclassifiedCount,
          kind == Kind.RENTAL_RECEIPT ? rentalReceipts.add(amount) : rentalReceipts,
          kind == Kind.RENTAL_COST
                  || kind == Kind.RENTAL_REFUND
                  || kind == Kind.RENTAL_REIMBURSEMENT
              ? rentalOperatingCosts.subtract(amount)
              : rentalOperatingCosts,
          kind == Kind.BUSINESS_FUNDING ? businessFunding.add(amount) : businessFunding,
          kind == Kind.CASH_WITHDRAWAL ? cashWithdrawals.subtract(amount) : cashWithdrawals);
    }
  }

  public record ClassifiedBooking(Entry entry, Kind kind, RentalSplit rentalSplit) {
    public ClassifiedBooking(Entry entry, Kind kind) {
      this(entry, kind, null);
    }
  }

  public record Report(
      Map<String, Totals> totals,
      List<EntryId> needsReview,
      List<ClassifiedBooking> bookings,
      Map<EntryId, Map<EntryId, BigDecimal>> adjustmentAllocations) {
    public Report {
      totals = Map.copyOf(totals);
      needsReview = List.copyOf(needsReview);
      bookings = List.copyOf(bookings);
      adjustmentAllocations = Map.copyOf(adjustmentAllocations);
    }

    public Map<EntryId, EntryId> adjustmentOriginals() {
      return adjustmentAllocations.entrySet().stream()
          .filter(item -> item.getValue().size() == 1)
          .collect(
              Collectors.toUnmodifiableMap(
                  Map.Entry::getKey, item -> item.getValue().keySet().iterator().next()));
    }

    public Map<EntryId, BigDecimal> spendingAmounts(ClassifiedBooking booking) {
      var entry = booking.entry();
      return switch (booking.kind()) {
        case SPENDING, ESTIMATED_ALLOCATION, ESTIMATED_WITHDRAWAL, CATEGORY_REIMBURSEMENT ->
            Map.of(entry.id(), entry.amount());
        case REFUND, REIMBURSEMENT, REVERSAL ->
            adjustmentAllocations.getOrDefault(entry.id(), Map.of());
        default -> Map.of();
      };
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
          result = result.record(booking, convertBooking);
        }
      }
      return result;
    }

    /** Expands manual selections from any source year, returning only this report's bookings. */
    public Set<EntryId> effectiveExclusions(Set<EntryId> excluded) {
      if (excluded.isEmpty()) {
        return Set.of();
      }
      var family = linkedBookings(excluded);
      return bookings.stream()
          .map(booking -> booking.entry().id())
          .filter(family::contains)
          .collect(Collectors.toUnmodifiableSet());
    }

    public Set<EntryId> linkedBookings(Set<EntryId> seeds) {
      var linked = new java.util.HashSet<>(seeds);
      int priorSize;
      do {
        priorSize = linked.size();
        adjustmentAllocations.forEach(
            (adjustment, allocations) -> {
              if (linked.contains(adjustment)
                  || allocations.keySet().stream().anyMatch(linked::contains)) {
                linked.add(adjustment);
                linked.addAll(allocations.keySet());
              }
            });
      } while (priorSize != linked.size());
      return Set.copyOf(linked);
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
        if (booking.rentalSplit() != null) {
          amounts.merge(Kind.RENTAL_RECEIPT, booking.rentalSplit().rentAmount(), BigDecimal::add);
          amounts.merge(
              Kind.RENTAL_REIMBURSEMENT,
              booking.rentalSplit().reimbursementAmount(),
              BigDecimal::add);
          continue;
        }
        Kind category =
            switch (booking.kind()) {
              case REIMBURSEMENT, REVERSAL, CATEGORY_REIMBURSEMENT -> Kind.REFUND;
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
      return amount(Kind.ESTIMATED_ALLOCATION).add(amount(Kind.ESTIMATED_WITHDRAWAL));
    }

    public BigDecimal refunds() {
      return amount(Kind.REFUND);
    }

    public BigDecimal taxCash() {
      return amount(Kind.TAX);
    }

    public BigDecimal transfers() {
      return amount(Kind.OWNED_TRANSFER)
          .add(amount(Kind.COMPENSATION))
          .add(amount(Kind.COVERED_CARD_TOP_UP));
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

    public BigDecimal rentalReceipts() {
      return amount(Kind.RENTAL_RECEIPT);
    }

    public BigDecimal rentalCostCash() {
      return amount(Kind.RENTAL_COST)
          .add(amount(Kind.RENTAL_REFUND))
          .add(amount(Kind.RENTAL_REIMBURSEMENT));
    }

    public BigDecimal businessFunding() {
      return amount(Kind.BUSINESS_FUNDING);
    }

    public BigDecimal withdrawalCash() {
      return amount(Kind.CASH_WITHDRAWAL);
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
