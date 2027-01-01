package com.smartbox.investory.investment.tax;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.smartbox.investory.investment.infrastructure.persistence.account.AccountEntity;
import com.smartbox.investory.investment.infrastructure.persistence.account.AccountRepository;
import com.smartbox.investory.investment.ledger.asset.persistence.AssetEntity;
import com.smartbox.investory.investment.ledger.asset.persistence.AssetRepository;
import com.smartbox.investory.investment.ledger.position.PositionType;
import com.smartbox.investory.investment.ledger.position.persistence.PositionEntity;
import com.smartbox.investory.investment.ledger.position.persistence.PositionRepository;
import com.smartbox.investory.investment.port.fx.TaxRateHistoryProvider;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.shared.time.ApplicationTime;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LedgerTaxEstimateServiceTest {
  @Test
  void estimatesSelectedOwnerFromLedgerButMarksItProvisional() {
    var accounts = mock(AccountRepository.class);
    var positions = mock(PositionRepository.class);
    var assets = mock(AssetRepository.class);
    var rates = mock(TaxRateHistoryProvider.class);
    var time = mock(ApplicationTime.class);
    when(time.today()).thenReturn(LocalDate.parse("2026-12-21"));
    var account = new AccountEntity();
    account.setId(1L);
    account.setOwner("A");
    account.setName("Trading");
    when(accounts.findAllByPortfolioId(10L)).thenReturn(List.of(account));
    var asset = new AssetEntity();
    asset.setId(2L);
    asset.setSymbol("XYZ");
    asset.setAssetType("EQUITY");
    asset.setMarketPriceUsd(new BigDecimal("8"));
    var date = ZonedDateTime.of(2026, 12, 1, 12, 0, 0, 0, ZoneId.of("Europe/Warsaw"));
    asset.setPriceUpdatedAt(date);
    var closed = new PositionEntity();
    closed.setAccount(1L);
    closed.setAssetId(2L);
    closed.setType(PositionType.BUY);
    closed.setOpenTime(date.minusDays(5));
    closed.setCloseTime(date);
    closed.setVolume(BigDecimal.ONE);
    closed.setPurchaseValue(new BigDecimal("10"));
    closed.setSaleValue(new BigDecimal("15"));
    closed.setCostCurrency(CurrencyType.USD);
    closed.setProfitCurrency(CurrencyType.USD);
    closed.setCommissionCurrency(CurrencyType.USD);
    closed.setCommission(BigDecimal.ZERO);
    var open = new PositionEntity();
    open.setAccount(1L);
    open.setAssetId(2L);
    open.setType(PositionType.BUY);
    open.setOpenTime(date.minusDays(3));
    open.setVolume(BigDecimal.ONE);
    open.setPurchaseValue(new BigDecimal("10"));
    open.setCostCurrency(CurrencyType.USD);
    when(positions.findAllByAccountIn(List.of(1L))).thenReturn(List.of(closed, open));
    when(assets.findAllById(Set.of(2L))).thenReturn(List.of(asset));
    when(rates.fetchPlnRates(any(), any()))
        .thenReturn(
            List.of(
                new TaxRateHistoryProvider.Observation(
                    CurrencyType.USD, LocalDate.parse("2026-11-25"), new BigDecimal("4")),
                new TaxRateHistoryProvider.Observation(
                    CurrencyType.USD, LocalDate.parse("2026-12-18"), new BigDecimal("4"))));
    var service = new LedgerTaxEstimateService(accounts, positions, assets, rates, time);
    var result =
        service.estimate(
            10L, new LedgerTaxEstimateService.Request("A", Set.of(1L), 2026, List.of()));
    assertEquals(new BigDecimal("3.80"), result.report().estimatedTaxPln());
    assertEquals(1, result.candidates().size());
    assertEquals(new BigDecimal("-8.00"), result.candidates().getFirst().resultProxyPln());
    assertFalse(result.report().warnings().isEmpty());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.estimate(
                10L, new LedgerTaxEstimateService.Request("B", Set.of(1L), 2026, List.of())));
  }
}
