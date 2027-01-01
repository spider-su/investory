package com.smartbox.investory.longterm.infrastructure.bond;

import org.springframework.data.jpa.repository.JpaRepository;

public interface BondReinvestmentDraftRepository
    extends JpaRepository<BondReinvestmentDraft, Long> {
  @org.springframework.data.jpa.repository.Query(
      "SELECT d FROM BondReinvestmentDraft d, BondEntity b WHERE d.sourceBondId = b.id AND b.portfolioId = :portfolioId AND b.archivedAt IS NULL AND d.state = com.smartbox.investory.longterm.infrastructure.bond.BondReinvestmentDraft.State.DRAFT")
  java.util.List<BondReinvestmentDraft> findByPortfolio(
      @org.springframework.data.repository.query.Param("portfolioId") Long portfolioId);
}
