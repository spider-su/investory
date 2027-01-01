package com.smartbox.investory.longterm.application.service;

import com.smartbox.investory.longterm.infrastructure.bond.*;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BondReinvestmentService {
  private final BondRepository bonds;
  private final BondReinvestmentDraftRepository drafts;
  private final Clock clock;
  private final com.smartbox.investory.longterm.infrastructure.cash.CashReserveRepository cash;

  public BondReinvestmentService(
      BondRepository bonds,
      BondReinvestmentDraftRepository drafts,
      Clock clock,
      com.smartbox.investory.longterm.infrastructure.cash.CashReserveRepository cash) {
    this.bonds = bonds;
    this.drafts = drafts;
    this.clock = clock;
    this.cash = cash;
  }

  @Transactional(readOnly = true)
  public List<BondReinvestmentDraft> list(Long portfolioId) {
    return drafts.findByPortfolio(portfolioId);
  }

  public record BondDraftSource(
      Long id,
      String name,
      com.smartbox.investory.shared.currency.CurrencyType currency,
      BigDecimal value,
      BigDecimal interestRate,
      LocalDate maturityDate) {}

  @Transactional(readOnly = true)
  public List<BondDraftSource> sources(Long portfolioId) {
    return bonds.findAllByPortfolioIdAndArchivedAtIsNullOrderByName(portfolioId).stream()
        .map(
            b ->
                new BondDraftSource(
                    b.getId(),
                    b.getName(),
                    b.getCurrency(),
                    b.getValue(),
                    b.getInterestRate(),
                    b.getMaturityDate()))
        .toList();
  }

  @Transactional
  public void save(
      Long portfolioId, Long bondId, BigDecimal value, BigDecimal rate, LocalDate maturity) {
    var source = bonds.lockByPortfolioAndId(portfolioId, bondId).orElseThrow();
    if (source.getArchivedAt() != null
        || value == null
        || value.signum() < 0
        || rate == null
        || rate.signum() < 0
        || maturity == null
        || !maturity.isAfter(source.getMaturityDate())
        || !maturity.isAfter(LocalDate.now(clock)))
      throw new IllegalArgumentException("Invalid reinvestment draft");
    var draft = drafts.findById(bondId).orElseGet(BondReinvestmentDraft::new);
    if (draft.getState() != BondReinvestmentDraft.State.DRAFT)
      throw new IllegalStateException("Draft is already confirmed");
    draft.setSourceBondId(bondId);
    draft.setValue(value);
    draft.setInterestRate(rate);
    draft.setMaturityDate(maturity);
    drafts.save(draft);
  }

  @Transactional
  public void confirm(Long portfolioId, Long bondId) {
    var source = bonds.lockByPortfolioAndId(portfolioId, bondId).orElseThrow();
    var draft = drafts.findById(bondId).orElseThrow();
    if (draft.getState() == BondReinvestmentDraft.State.CONFIRMED) return;
    if (source.getArchivedAt() != null || LocalDate.now(clock).isBefore(source.getMaturityDate()))
      throw new IllegalArgumentException("Bond must be active and mature before confirmation");
    if (!draft.getMaturityDate().isAfter(LocalDate.now(clock)))
      throw new IllegalArgumentException("Replacement has already matured");
    BigDecimal difference = draft.getValue().subtract(source.getValue());
    if (difference.signum() != 0) {
      var reserves = cash.lockAvailable(portfolioId, source.getCurrency(), LocalDate.now(clock));
      if (reserves.isEmpty() && difference.signum() < 0) {
        var reserve = new com.smartbox.investory.longterm.infrastructure.cash.CashReserveEntity();
        reserve.setPortfolioId(portfolioId);
        reserve.setCurrency(source.getCurrency());
        reserve.setName("Reinvestment cash");
        reserve.setAcquisitionDate(LocalDate.now(clock));
        reserve.setValue(difference.negate());
        cash.save(reserve);
      } else {
        if (reserves.isEmpty()) throw new IllegalArgumentException("Insufficient available cash");
        if (difference.signum() > 0) {
          BigDecimal available =
              reserves.stream()
                  .map(c -> c.getValue().max(BigDecimal.ZERO))
                  .reduce(BigDecimal.ZERO, BigDecimal::add);
          if (available.compareTo(difference) < 0)
            throw new IllegalArgumentException("Insufficient available cash");
          BigDecimal remaining = difference;
          for (var reserve : reserves) {
            BigDecimal debit = reserve.getValue().max(BigDecimal.ZERO).min(remaining);
            reserve.setValue(reserve.getValue().subtract(debit));
            remaining = remaining.subtract(debit);
          }
        } else {
          var reserve = reserves.getFirst();
          reserve.setValue(reserve.getValue().add(difference.negate()));
        }
        cash.saveAll(reserves);
      }
    }
    var replacement = new BondEntity();
    replacement.setPortfolioId(portfolioId);
    replacement.setName(source.getName() + " reinvestment");
    replacement.setCurrency(source.getCurrency());
    replacement.setAcquisitionDate(LocalDate.now(clock));
    replacement.setValue(draft.getValue());
    replacement.setInterestRate(draft.getInterestRate());
    replacement.setMaturityDate(draft.getMaturityDate());
    replacement.setNotes("Reinvestment of bond " + source.getId());
    source.setArchivedAt(LocalDate.now(clock));
    bonds.save(source);
    bonds.save(replacement);
    draft.setReplacementBondId(replacement.getId());
    draft.setState(BondReinvestmentDraft.State.CONFIRMED);
    drafts.save(draft);
  }
}
