package com.smartbox.investory.investment.tax;

import com.smartbox.investory.shared.currency.CurrencyType;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Polish securities planning only. Inputs must identify the taxpayer, account wrapper, actual
 * transfer-of-ownership dates and gross amounts. No orders are placed. Other income categories are
 * deliberately not netted into securities.
 */
public final class AnnualTaxOptimizer {
  private static final MathContext MC = MathContext.DECIMAL128;
  private static final BigDecimal RATE = new BigDecimal("0.19");
  private static final BigDecimal FIVE_MILLION = new BigDecimal("5000000");

  public enum Wrapper {
    TAXABLE_SECURITIES,
    IKE,
    IKZE,
    CRYPTO,
    DIVIDEND,
    INTEREST,
    OTHER
  }

  public enum Side {
    BUY,
    SELL
  }

  public record Money(BigDecimal amount, CurrencyType currency, LocalDate date) {
    public Money {
      Objects.requireNonNull(amount);
      Objects.requireNonNull(currency);
      Objects.requireNonNull(date);
      if (amount.signum() < 0) throw new IllegalArgumentException("Negative money");
    }
  }

  /** Sequence disambiguates transactions on the same date; amounts exclude fees. */
  public record Trade(
      String owner,
      long account,
      String instrument,
      Wrapper wrapper,
      Side side,
      LocalDate settlement,
      long sequence,
      BigDecimal quantity,
      Money gross,
      Money fee,
      boolean settlementConfirmed) {
    public Trade {
      Objects.requireNonNull(owner);
      Objects.requireNonNull(instrument);
      Objects.requireNonNull(wrapper);
      Objects.requireNonNull(side);
      Objects.requireNonNull(settlement);
      Objects.requireNonNull(gross);
      Objects.requireNonNull(fee);
      if (quantity == null || quantity.signum() <= 0)
        throw new IllegalArgumentException("Invalid quantity");
    }
  }

  /** Remaining balance must come from filed returns, not broker P&L. */
  public record PriorLoss(
      int year, BigDecimal original, BigDecimal remaining, boolean oneTimeUsed) {
    public PriorLoss {
      if (original == null
          || remaining == null
          || original.signum() <= 0
          || remaining.signum() < 0
          || remaining.compareTo(original) > 0)
        throw new IllegalArgumentException("Invalid loss balance");
    }
  }

  @FunctionalInterface
  public interface TaxFx {
    /** NBP Table A rate published strictly before the date; throw if unavailable. */
    BigDecimal rate(CurrencyType currency, LocalDate date);
  }

  public record HoldingKey(long account, String instrument) {}

  public record Lot(LocalDate date, BigDecimal quantity, BigDecimal costPln) {}

  public record Report(
      int year,
      BigDecimal proceedsPln,
      BigDecimal costsPln,
      BigDecimal realizedPln,
      BigDecimal priorLossUsedPln,
      BigDecimal taxablePln,
      BigDecimal estimatedTaxPln,
      BigDecimal currentYearLossPln,
      List<PriorLoss> remainingPriorLosses,
      Map<HoldingKey, List<Lot>> holdings,
      List<String> warnings) {}

  public record Scenario(
      String name,
      Report before,
      Report after,
      BigDecimal taxReductionPln,
      BigDecimal transactionCostsPln,
      BigDecimal netImmediateBenefitPln,
      List<String> warnings) {}

  public Report calculate(
      String owner,
      int year,
      List<Trade> trades,
      List<PriorLoss> losses,
      boolean historyComplete,
      TaxFx fx) {
    Objects.requireNonNull(owner);
    var holdings = new HashMap<HoldingKey, List<Lot>>();
    var warnings = new ArrayList<String>();
    if (!historyComplete)
      warnings.add("Transaction history or filed loss balances are incomplete.");
    BigDecimal proceeds = BigDecimal.ZERO;
    BigDecimal costs = BigDecimal.ZERO;
    var ordered =
        trades.stream()
            .filter(
                t ->
                    t.owner().equals(owner)
                        && t.wrapper() == Wrapper.TAXABLE_SECURITIES
                        && t.settlement().getYear() <= year)
            .sorted(Comparator.comparing(Trade::settlement).thenComparingLong(Trade::sequence))
            .toList();
    for (Trade trade : ordered) {
      if (!trade.settlementConfirmed() && !warnings.contains("Unconfirmed settlement dates."))
        warnings.add("Unconfirmed settlement dates.");
      var key = new HoldingKey(trade.account(), trade.instrument());
      var lots = holdings.computeIfAbsent(key, ignored -> new ArrayList<>());
      BigDecimal gross = convert(trade.gross(), fx);
      BigDecimal fee = convert(trade.fee(), fx);
      if (trade.side() == Side.BUY) {
        lots.add(new Lot(trade.settlement(), trade.quantity(), gross.add(fee)));
      } else {
        BigDecimal basis = consume(lots, trade.quantity());
        if (trade.settlement().getYear() == year) {
          proceeds = proceeds.add(gross);
          costs = costs.add(basis).add(fee);
        }
      }
    }
    var frozen = new HashMap<HoldingKey, List<Lot>>();
    holdings.forEach((key, value) -> frozen.put(key, List.copyOf(value)));
    return summarize(year, proceeds, costs, losses, Map.copyOf(frozen), warnings);
  }

  Report summarize(
      int year,
      BigDecimal proceeds,
      BigDecimal costs,
      List<PriorLoss> losses,
      Map<HoldingKey, List<Lot>> holdings,
      List<String> warnings) {
    BigDecimal realized = proceeds.subtract(costs);
    BigDecimal taxable = realized.max(BigDecimal.ZERO);
    BigDecimal used = BigDecimal.ZERO;
    var remaining = new ArrayList<PriorLoss>();
    var seen = new java.util.HashSet<Integer>();
    for (PriorLoss loss :
        losses.stream().sorted(Comparator.comparingInt(PriorLoss::year)).toList()) {
      if (!seen.add(loss.year())) throw new IllegalArgumentException("Duplicate loss year");
      if (loss.year() >= year || loss.year() < year - 5) continue;
      // A one-time deduction up to PLN 5m or the ordinary 50% annual limit.
      BigDecimal cap = loss.original().multiply(new BigDecimal("0.5"));
      if (!loss.oneTimeUsed()) cap = cap.max(loss.original().min(FIVE_MILLION));
      BigDecimal deduction = taxable.min(loss.remaining()).min(cap);
      boolean oneTime =
          loss.oneTimeUsed()
              || deduction.compareTo(loss.original().multiply(new BigDecimal("0.5"))) > 0;
      taxable = taxable.subtract(deduction);
      used = used.add(deduction);
      remaining.add(
          new PriorLoss(
              loss.year(), loss.original(), loss.remaining().subtract(deduction), oneTime));
    }
    return new Report(
        year,
        money(proceeds),
        money(costs),
        money(realized),
        money(used),
        money(taxable),
        money(taxable.multiply(RATE)),
        money(realized.negate().max(BigDecimal.ZERO)),
        List.copyOf(remaining),
        Map.copyOf(holdings),
        List.copyOf(warnings));
  }

  public Scenario simulate(
      String name,
      String owner,
      int year,
      List<Trade> history,
      List<Trade> proposed,
      List<PriorLoss> losses,
      boolean complete,
      TaxFx fx) {
    Report before = calculate(owner, year, history, losses, complete, fx);
    var combined = new ArrayList<>(history);
    combined.addAll(proposed);
    Report after = calculate(owner, year, combined, losses, complete, fx);
    BigDecimal fees =
        proposed.stream()
            .filter(t -> t.owner().equals(owner))
            .map(t -> convert(t.fee(), fx))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    var warnings = new ArrayList<String>();
    for (Trade trade : proposed) {
      String warning = settlementWarning(year, trade.settlement(), trade.settlementConfirmed());
      if (!warning.isEmpty()) warnings.add(trade.instrument() + ": " + warning);
    }
    return new Scenario(
        name,
        before,
        after,
        before.estimatedTaxPln().subtract(after.estimatedTaxPln()),
        money(fees),
        money(before.estimatedTaxPln().subtract(after.estimatedTaxPln()).subtract(fees)),
        List.copyOf(warnings));
  }

  /**
   * Smallest tradable FIFO prefix realizing at least targetLossPln, or empty if impossible. Fixed
   * sale fee included. Search each lot segment separately: FIFO loss need not be monotonic across
   * lots. The caller supplies the executable quantity increment and settlement date.
   */
  public java.util.Optional<BigDecimal> quantityForLoss(
      List<Lot> lots,
      Money pricePerUnit,
      Money saleFee,
      BigDecimal step,
      BigDecimal targetLossPln,
      TaxFx fx) {
    if (step.signum() <= 0 || targetLossPln.signum() <= 0)
      throw new IllegalArgumentException("Positive step and target required");
    BigDecimal price = convert(pricePerUnit, fx);
    BigDecimal fee = convert(saleFee, fx);
    BigDecimal cumulative = BigDecimal.ZERO;
    long low = 1;
    for (Lot lot : lots) {
      cumulative = cumulative.add(lot.quantity());
      long high = cumulative.divide(step, 0, RoundingMode.FLOOR).longValueExact();
      if (high < low) continue;
      if (lossAt(lots, step.multiply(BigDecimal.valueOf(low)), price, fee).compareTo(targetLossPln)
          >= 0) return java.util.Optional.of(step.multiply(BigDecimal.valueOf(low)));
      if (lossAt(lots, step.multiply(BigDecimal.valueOf(high)), price, fee).compareTo(targetLossPln)
          >= 0) {
        long left = low, right = high;
        while (left < right) {
          long mid = left + (right - left) / 2;
          if (lossAt(lots, step.multiply(BigDecimal.valueOf(mid)), price, fee)
                  .compareTo(targetLossPln)
              >= 0) right = mid;
          else left = mid + 1;
        }
        return java.util.Optional.of(step.multiply(BigDecimal.valueOf(left)));
      }
      low = high + 1;
    }
    return java.util.Optional.empty();
  }

  public static String settlementWarning(
      int year, LocalDate expectedSettlement, boolean confirmed) {
    if (expectedSettlement == null)
      return "Settlement date unknown; do not rely on year-end inclusion.";
    if (expectedSettlement.getYear() != year) return "Settlement outside tax year.";
    if (!confirmed) return "Expected settlement only; confirm with broker.";
    return "";
  }

  private static BigDecimal lossAt(
      List<Lot> original, BigDecimal quantity, BigDecimal price, BigDecimal fee) {
    return consume(new ArrayList<>(original), quantity)
        .subtract(quantity.multiply(price, MC))
        .add(fee);
  }

  private static BigDecimal consume(List<Lot> lots, BigDecimal quantity) {
    BigDecimal remaining = quantity, cost = BigDecimal.ZERO;
    while (remaining.signum() > 0) {
      if (lots.isEmpty())
        throw new IllegalArgumentException("Missing acquisition history or short sale");
      Lot lot = lots.getFirst();
      BigDecimal take = remaining.min(lot.quantity());
      BigDecimal part =
          take.compareTo(lot.quantity()) == 0
              ? lot.costPln()
              : lot.costPln().multiply(take, MC).divide(lot.quantity(), MC);
      cost = cost.add(part);
      remaining = remaining.subtract(take);
      if (take.compareTo(lot.quantity()) == 0) lots.removeFirst();
      else
        lots.set(
            0, new Lot(lot.date(), lot.quantity().subtract(take), lot.costPln().subtract(part)));
    }
    return cost;
  }

  private static BigDecimal convert(Money money, TaxFx fx) {
    BigDecimal rate =
        money.currency() == CurrencyType.PLN
            ? BigDecimal.ONE
            : Objects.requireNonNull(fx.rate(money.currency(), money.date()), "Missing NBP rate");
    if (rate.signum() <= 0) throw new IllegalArgumentException("Invalid NBP rate");
    return money.amount().multiply(rate, MC);
  }

  private static BigDecimal money(BigDecimal value) {
    return value.setScale(2, RoundingMode.HALF_UP);
  }
}
