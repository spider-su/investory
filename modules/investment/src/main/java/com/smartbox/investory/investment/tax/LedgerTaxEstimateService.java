package com.smartbox.investory.investment.tax;

import com.smartbox.investory.investment.infrastructure.persistence.account.AccountRepository;
import com.smartbox.investory.investment.ledger.asset.persistence.AssetRepository;
import com.smartbox.investory.investment.ledger.position.PositionSettlementModel;
import com.smartbox.investory.investment.ledger.position.PositionType;
import com.smartbox.investory.investment.ledger.position.persistence.PositionRepository;
import com.smartbox.investory.investment.port.fx.TaxRateHistoryProvider;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.shared.time.ApplicationTime;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Provisional read model. Broker timestamps and combined fees are not tax evidence. */
@Service
@RequiredArgsConstructor
public class LedgerTaxEstimateService implements LedgerTaxEstimateOperations {
  private static final Set<String> SECURITIES = Set.of("EQUITY", "ETF", "REIT", "FUND", "BOND");
  private static final ZoneId WARSAW = ZoneId.of("Europe/Warsaw");
  private final AccountRepository accounts;
  private final PositionRepository positions;
  private final AssetRepository assets;
  private final TaxRateHistoryProvider rates;
  private final ApplicationTime time;
  private final AnnualTaxOptimizer optimizer = new AnnualTaxOptimizer();

  /** Account IDs must be explicitly confirmed as taxable by the caller. */
  public record Request(
      String owner,
      Set<Long> taxableAccountIds,
      int year,
      List<AnnualTaxOptimizer.PriorLoss> filedLosses) {}

  public record Candidate(
      long account,
      String instrument,
      BigDecimal quantity,
      BigDecimal quoteUsd,
      ZonedDateTime quoteUpdatedAt,
      BigDecimal basisPln,
      BigDecimal proceedsProxyPln,
      BigDecimal resultProxyPln,
      BigDecimal taxReductionProxyPln) {}

  public record Estimate(
      AnnualTaxOptimizer.Report report, List<Candidate> candidates, int skippedRows) {}

  private static BigDecimal money(BigDecimal amount) {
    return amount.setScale(2, java.math.RoundingMode.HALF_UP);
  }

  @Transactional(readOnly = true)
  public Estimate estimate(long portfolioId, Request request) {
    var selected =
        accounts.findAllByPortfolioId(portfolioId).stream()
            .filter(
                a ->
                    a.getOwner().equals(request.owner())
                        && request.taxableAccountIds().contains(a.getId()))
            .toList();
    if (selected.size() != request.taxableAccountIds().size())
      throw new IllegalArgumentException("Account outside selected owner or portfolio");
    if (selected.stream()
        .anyMatch(
            a ->
                a.getName().toUpperCase(java.util.Locale.ROOT).startsWith("IKE")
                    || a.getName().toUpperCase(java.util.Locale.ROOT).startsWith("IKZE")))
      throw new IllegalArgumentException("Retirement accounts cannot be taxable securities");
    var ids = selected.stream().map(a -> a.getId()).toList();
    var rows =
        ids.isEmpty()
            ? List
                .<com.smartbox.investory.investment.ledger.position.persistence.PositionEntity>of()
            : positions.findAllByAccountIn(ids);
    var assetIds =
        rows.stream().map(p -> p.getAssetId()).collect(java.util.stream.Collectors.toSet());
    var assetMap =
        new HashMap<Long, com.smartbox.investory.investment.ledger.asset.persistence.AssetEntity>();
    assets.findAllById(assetIds).forEach(a -> assetMap.put(a.getId(), a));
    LocalDate today = time.today();
    LocalDate first =
        rows.stream()
            .filter(p -> p.getOpenTime() != null)
            .map(p -> p.getOpenTime().withZoneSameInstant(WARSAW).toLocalDate())
            .min(LocalDate::compareTo)
            .orElse(today);
    var fx = new NbpTaxRates(rates.fetchPlnRates(first.minusDays(10), today.minusDays(1)));
    var warnings =
        new ArrayList<String>(
            List.of(
                "Provisional only: broker timestamps are not confirmed settlement dates.",
                "Combined fees are translated at close date; fee completeness and historical elections need review.",
                "Cached quotes and FX are not executable prices. Account tax wrappers are caller-selected.",
                "Excluded result-only instruments, corporate actions and missing history need separate review."));
    BigDecimal proceeds = BigDecimal.ZERO, costs = BigDecimal.ZERO;
    int skipped = 0;
    var open = new HashMap<AnnualTaxOptimizer.HoldingKey, BigDecimal[]>();
    for (var p : rows) {
      var asset = assetMap.get(p.getAssetId());
      if (asset == null
          || !SECURITIES.contains(asset.getAssetType())
          || p.getSettlementModel() != PositionSettlementModel.CASH_SETTLED
          || p.getType() != PositionType.BUY) continue;
      var opened =
          p.getOpenTime() == null
              ? null
              : p.getOpenTime().withZoneSameInstant(WARSAW).toLocalDate();
      var closed =
          p.getCloseTime() == null
              ? null
              : p.getCloseTime().withZoneSameInstant(WARSAW).toLocalDate();
      if (closed != null && closed.getYear() != request.year()) continue;
      if (opened == null
          || p.getPurchaseValue() == null
          || p.getCostCurrency() == null
          || (closed != null && (p.getSaleValue() == null || p.getProfitCurrency() == null))
          || p.getVolume() == null
          || p.getVolume().signum() <= 0) {
        skipped++;
        continue;
      }
      BigDecimal basis = p.getPurchaseValue().multiply(fx.rate(p.getCostCurrency(), opened));
      if (closed != null) {
        proceeds = proceeds.add(p.getSaleValue().multiply(fx.rate(p.getProfitCurrency(), closed)));
        costs = costs.add(basis);
        if (p.getCommission() != null && p.getCommissionCurrency() != null)
          costs =
              costs.add(
                  p.getCommission().abs().multiply(fx.rate(p.getCommissionCurrency(), closed)));
      } else {
        if (p.getCommission() != null && p.getCommissionCurrency() != null)
          basis =
              basis.add(
                  p.getCommission().abs().multiply(fx.rate(p.getCommissionCurrency(), opened)));
        var key = new AnnualTaxOptimizer.HoldingKey(p.getAccount(), asset.getSymbol());
        var values =
            open.computeIfAbsent(key, k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
        values[0] = values[0].add(p.getVolume());
        values[1] = values[1].add(basis);
      }
    }
    if (skipped > 0) warnings.add("Incomplete position rows skipped: " + skipped);
    var report =
        optimizer.summarize(
            request.year(), proceeds, costs, request.filedLosses(), Map.of(), warnings);
    var bySymbol =
        new HashMap<
            String, com.smartbox.investory.investment.ledger.asset.persistence.AssetEntity>();
    assetMap.values().forEach(a -> bySymbol.put(a.getSymbol(), a));
    var candidates = new ArrayList<Candidate>();
    for (var entry : open.entrySet()) {
      if (request.year() != today.getYear()) break;
      var asset = bySymbol.get(entry.getKey().instrument());
      if (asset == null || asset.getMarketPriceUsd() == null || asset.getPriceUpdatedAt() == null)
        continue;
      var qty = entry.getValue()[0];
      var basis = entry.getValue()[1];
      var value =
          qty.multiply(asset.getMarketPriceUsd()).multiply(fx.rate(CurrencyType.USD, today));
      var result = value.subtract(basis);
      if (result.signum() >= 0) continue;
      var after =
          optimizer.summarize(
              request.year(),
              proceeds.add(value),
              costs.add(basis),
              request.filedLosses(),
              Map.of(),
              warnings);
      candidates.add(
          new Candidate(
              entry.getKey().account(),
              asset.getSymbol(),
              qty,
              asset.getMarketPriceUsd(),
              asset.getPriceUpdatedAt(),
              money(basis),
              money(value),
              money(result),
              report.estimatedTaxPln().subtract(after.estimatedTaxPln())));
    }
    candidates.sort(java.util.Comparator.comparing(Candidate::resultProxyPln));
    return new Estimate(report, List.copyOf(candidates), skipped);
  }
}
