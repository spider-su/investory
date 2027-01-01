package com.smartbox.investory.longterm.infrastructure.bond;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "bond_reinvestment_draft")
@Getter
@Setter
public class BondReinvestmentDraft {
  @Id
  @Column(name = "source_bond_id")
  private Long sourceBondId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private State state = State.DRAFT;

  @Column(name = "replacement_bond_id")
  private Long replacementBondId;

  public enum State {
    DRAFT,
    CONFIRMED
  }

  @Column(nullable = false)
  private BigDecimal value;

  @Column(name = "interest_rate", nullable = false)
  private BigDecimal interestRate;

  @Column(name = "maturity_date", nullable = false)
  private LocalDate maturityDate;
}
