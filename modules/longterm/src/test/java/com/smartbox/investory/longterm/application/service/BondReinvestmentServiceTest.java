package com.smartbox.investory.longterm.application.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.smartbox.investory.longterm.infrastructure.bond.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class BondReinvestmentServiceTest {
  @Test
  void confirmationRetiresSourceAndRecordsReplacementOnce() {
    var bonds = mock(BondRepository.class);
    var drafts = mock(BondReinvestmentDraftRepository.class);
    var source = new BondEntity();
    source.setId(11L);
    source.setName("Original");
    source.setValue(new BigDecimal("100"));
    source.setMaturityDate(LocalDate.of(2027, 1, 1));
    var draft = new BondReinvestmentDraft();
    draft.setSourceBondId(11L);
    draft.setValue(new BigDecimal("100"));
    draft.setInterestRate(new BigDecimal("0.04"));
    draft.setMaturityDate(LocalDate.of(2028, 1, 1));
    when(bonds.lockByPortfolioAndId(1L, 11L)).thenReturn(Optional.of(source));
    when(drafts.findById(11L)).thenReturn(Optional.of(draft));
    when(bonds.save(any()))
        .thenAnswer(
            call -> {
              BondEntity bond = call.getArgument(0);
              if (bond.getId() == null) bond.setId(12L);
              return bond;
            });
    var service =
        new BondReinvestmentService(
            bonds,
            drafts,
            Clock.fixed(Instant.parse("2027-01-02T00:00:00Z"), ZoneOffset.UTC),
            mock(com.smartbox.investory.longterm.infrastructure.cash.CashReserveRepository.class));
    service.confirm(1L, 11L);
    assertEquals(LocalDate.of(2027, 1, 2), source.getArchivedAt());
    assertEquals(BondReinvestmentDraft.State.CONFIRMED, draft.getState());
    assertEquals(12L, draft.getReplacementBondId());
    service.confirm(1L, 11L);
    verify(bonds, times(2)).save(any());
  }
}
