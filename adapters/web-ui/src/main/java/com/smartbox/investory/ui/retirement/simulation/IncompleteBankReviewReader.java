package com.smartbox.investory.ui.retirement.simulation;

import java.util.Optional;

public interface IncompleteBankReviewReader {
  Optional<Summary> latest(Long portfolioId, int year);

  record Summary(
      long revision,
      String reason,
      int fullyCoveredAccounts,
      int registeredAccounts,
      int unresolvedBookings) {}
}
