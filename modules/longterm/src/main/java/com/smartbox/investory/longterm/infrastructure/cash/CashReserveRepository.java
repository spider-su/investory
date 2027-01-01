package com.smartbox.investory.longterm.infrastructure.cash;

import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CashReserveRepository extends JpaRepository<CashReserveEntity, Long> {
  List<CashReserveEntity> findAllByPortfolioIdAndArchivedAtIsNullOrderByName(Long portfolioId);

  List<CashReserveEntity> findAllByPortfolioIdAndArchivedAtIsNotNullOrderByName(Long portfolioId);

  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  @org.springframework.data.jpa.repository.Query(
      "SELECT c FROM CashReserveEntity c WHERE c.portfolioId = :portfolioId AND c.currency = :currency AND c.archivedAt IS NULL AND (c.maturityDate IS NULL OR c.maturityDate <= :date) AND (c.acquisitionDate IS NULL OR c.acquisitionDate <= :date) ORDER BY c.id")
  List<CashReserveEntity> lockAvailable(
      @org.springframework.data.repository.query.Param("portfolioId") Long portfolioId,
      @org.springframework.data.repository.query.Param("currency")
          com.smartbox.investory.shared.currency.CurrencyType currency,
      @org.springframework.data.repository.query.Param("date") java.time.LocalDate date);

  @org.springframework.data.jpa.repository.Modifying
  @org.springframework.data.jpa.repository.Query(
      value =
          "INSERT INTO investory.bond_reinvestment_cash(source_bond_id,reserve_id,effective_date,amount) VALUES (:source,:reserve,:date,:amount)",
      nativeQuery = true)
  void recordTransfer(
      Long source, Long reserve, java.time.LocalDate date, java.math.BigDecimal amount);

  @org.springframework.data.jpa.repository.Query(
      value =
          "SELECT coalesce(sum(amount),0) FROM investory.bond_reinvestment_cash WHERE reserve_id=:reserve AND effective_date > :date",
      nativeQuery = true)
  java.math.BigDecimal transfersAfter(Long reserve, java.time.LocalDate date);

  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  @org.springframework.data.jpa.repository.Query(
      "SELECT c FROM CashReserveEntity c WHERE c.portfolioId=:portfolioId AND c.id=:id")
  Optional<CashReserveEntity> lockByPortfolioAndId(Long portfolioId, Long id);

  Optional<CashReserveEntity> findByIdAndPortfolioId(Long id, Long portfolioId);

  Optional<CashReserveEntity> findByPortfolioIdAndExternalKey(Long portfolioId, String externalKey);
}
