package com.smartbox.investory.investment.tax;

import java.util.List;

/** Read-only annual tax planning boundary. */
public interface AnnualTaxPlanningOperations {
  List<AnnualTaxPlanningService.PositionEvidence> evidence(
      long portfolioId, String owner, int fromYear);

  AnnualTaxPlanningService.Result plan(long portfolioId, AnnualTaxPlanningService.Plan plan);
}
