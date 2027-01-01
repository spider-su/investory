package com.smartbox.investory.investment.tax;

import com.smartbox.investory.investment.infrastructure.persistence.account.AccountRepository;
import com.smartbox.investory.investment.ledger.position.persistence.PositionRepository;
import com.smartbox.investory.investment.port.fx.TaxRateHistoryProvider;
import com.smartbox.investory.investment.tax.AnnualTaxOptimizer.HoldingKey;
import com.smartbox.investory.shared.time.ApplicationTime;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read-only planning boundary. Explicit tax evidence is required; ledger P&L is not tax basis. */
@Service
@RequiredArgsConstructor
public class AnnualTaxPlanningService implements AnnualTaxPlanningOperations {
  private final AccountRepository accounts;
  private final PositionRepository positions;
  private final TaxRateHistoryProvider rates;
  private final ApplicationTime time;
  private final AnnualTaxOptimizer optimizer = new AnnualTaxOptimizer();

  public record Plan(
      String owner,
      int year,
      boolean historyComplete,
      List<AnnualTaxOptimizer.Trade> history,
      List<AnnualTaxOptimizer.PriorLoss> losses,
      List<Alternative> alternatives,
      List<Candidate> candidates) {}

  public record Alternative(String name, List<AnnualTaxOptimizer.Trade> trades) {}

  public record Candidate(
      HoldingKey holding,
      AnnualTaxOptimizer.Money pricePerUnit,
      AnnualTaxOptimizer.Money saleFee,
      java.math.BigDecimal quantityStep,
      java.math.BigDecimal targetLossPln,
      LocalDate expectedSettlement) {}

  public record Suggestion(
      HoldingKey holding, java.math.BigDecimal quantity, String deadlineWarning) {}

  public record Result(
      AnnualTaxOptimizer.Report baseline,
      List<AnnualTaxOptimizer.Scenario> scenarios,
      List<Suggestion> suggestions) {}

  /**
   * Ledger evidence only: dates are broker timestamps, not verified settlement dates. Combined
   * commissions cannot be assigned to acquisition/disposal without source evidence.
   */
  public record PositionEvidence(
      long account,
      String accountName,
      String owner,
      Long positionId,
      String instrument,
      String settlementModel,
      String side,
      ZonedDateTime opened,
      ZonedDateTime closed,
      BigDecimal quantity,
      BigDecimal purchaseValue,
      String costCurrency,
      BigDecimal saleValue,
      String proceedsCurrency,
      BigDecimal combinedCommission,
      String commissionCurrency,
      Long importHistoryId) {}

  @Transactional(readOnly = true)
  public List<PositionEvidence> evidence(long portfolioId, String owner, int fromYear) {
    var selected =
        accounts.findAllByPortfolioId(portfolioId).stream()
            .filter(a -> a.getOwner().equals(owner))
            .collect(java.util.stream.Collectors.toMap(a -> a.getId(), a -> a));
    if (selected.isEmpty()) return List.of();
    return positions.findAllByAccountIn(selected.keySet()).stream()
        .filter(p -> p.getCloseTime() == null || p.getCloseTime().getYear() >= fromYear)
        .map(
            p ->
                new PositionEvidence(
                    p.getAccount(),
                    selected.get(p.getAccount()).getName(),
                    owner,
                    p.getId(),
                    p.getCanonicalSymbol(),
                    p.getSettlementModel().name(),
                    p.getType().name(),
                    p.getOpenTime(),
                    p.getCloseTime(),
                    p.getVolume(),
                    p.getPurchaseValue(),
                    p.getCostCurrency().name(),
                    p.getSaleValue(),
                    p.getProfitCurrency().name(),
                    p.getCommission(),
                    p.getCommissionCurrency().name(),
                    p.getImportHistoryId()))
        .toList();
  }

  @Transactional(readOnly = true)
  public Result plan(long portfolioId, Plan plan) {
    var allowed =
        accounts.findAllByPortfolioId(portfolioId).stream()
            .filter(a -> a.getOwner().equals(plan.owner()))
            .collect(java.util.stream.Collectors.toMap(a -> a.getId(), a -> a));
    var all = new ArrayList<>(plan.history());
    for (var alternative : plan.alternatives()) all.addAll(alternative.trades());
    for (var trade : all) {
      if (!trade.owner().equals(plan.owner()) || !allowed.containsKey(trade.account()))
        throw new IllegalArgumentException(
            "Account does not belong to selected portfolio and owner");
      var accountName = allowed.get(trade.account()).getName().toUpperCase(java.util.Locale.ROOT);
      if (trade.wrapper() == AnnualTaxOptimizer.Wrapper.TAXABLE_SECURITIES
          && (accountName.startsWith("IKE") || accountName.startsWith("IKZE")))
        throw new IllegalArgumentException("Retirement account marked as taxable");
    }
    for (var candidate : plan.candidates()) {
      if (!allowed.containsKey(candidate.holding().account()))
        throw new IllegalArgumentException("Candidate account outside selected owner");
    }
    var dates = new ArrayList<LocalDate>();
    for (var trade : all) {
      dates.add(trade.gross().date());
      dates.add(trade.fee().date());
    }
    for (var candidate : plan.candidates()) {
      dates.add(candidate.pricePerUnit().date());
      dates.add(candidate.saleFee().date());
    }
    LocalDate today = time.today();
    if (dates.stream().anyMatch(d -> d.isAfter(today)))
      throw new IllegalArgumentException("Future FX dates are unknown; use a dated price estimate");
    LocalDate from = dates.stream().min(LocalDate::compareTo).orElse(today).minusDays(10);
    LocalDate to = dates.stream().max(LocalDate::compareTo).orElse(today).minusDays(1);
    var fx = new NbpTaxRates(rates.fetchPlnRates(from, to));
    var baseline =
        optimizer.calculate(
            plan.owner(), plan.year(), plan.history(), plan.losses(), plan.historyComplete(), fx);
    var scenarios =
        plan.alternatives().stream()
            .map(
                a ->
                    optimizer.simulate(
                        a.name(),
                        plan.owner(),
                        plan.year(),
                        plan.history(),
                        a.trades(),
                        plan.losses(),
                        plan.historyComplete(),
                        fx))
            .toList();
    var suggestions = new ArrayList<Suggestion>();
    for (var candidate : plan.candidates()) {
      var lots = baseline.holdings().getOrDefault(candidate.holding(), List.of());
      var quantity =
          optimizer.quantityForLoss(
              lots,
              candidate.pricePerUnit(),
              candidate.saleFee(),
              candidate.quantityStep(),
              candidate.targetLossPln(),
              fx);
      suggestions.add(
          new Suggestion(
              candidate.holding(),
              quantity.orElse(null),
              AnnualTaxOptimizer.settlementWarning(
                  plan.year(), candidate.expectedSettlement(), false)));
    }
    return new Result(baseline, scenarios, List.copyOf(suggestions));
  }
}
