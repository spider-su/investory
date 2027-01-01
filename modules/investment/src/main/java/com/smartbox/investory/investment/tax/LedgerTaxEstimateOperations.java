package com.smartbox.investory.investment.tax;

/** Read-only ledger estimate boundary. */
public interface LedgerTaxEstimateOperations {
  LedgerTaxEstimateService.Estimate estimate(
      long portfolioId, LedgerTaxEstimateService.Request request);
}
