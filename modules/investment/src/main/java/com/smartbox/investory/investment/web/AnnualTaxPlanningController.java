package com.smartbox.investory.investment.web;

import com.smartbox.investory.investment.tax.AnnualTaxOptimizer;
import com.smartbox.investory.investment.tax.AnnualTaxPlanningOperations;
import com.smartbox.investory.investment.tax.AnnualTaxPlanningService;
import com.smartbox.investory.investment.tax.LedgerTaxEstimateOperations;
import com.smartbox.investory.investment.tax.LedgerTaxEstimateService;
import com.smartbox.investory.investment.tax.SettlementCalendar;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Calculation only; does not persist plans or submit orders. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/portfolios/{portfolioId}/investment/tax")
public class AnnualTaxPlanningController {
  private final AnnualTaxPlanningOperations service;
  private final LedgerTaxEstimateOperations ledger;

  @GetMapping("/ledger-evidence")
  public java.util.List<AnnualTaxPlanningService.PositionEvidence> evidence(
      @PathVariable long portfolioId, @RequestParam String owner, @RequestParam int fromYear) {
    return service.evidence(portfolioId, owner, fromYear);
  }

  public record SettlementRequest(
      LocalDate tradeDate, int businessDays, int taxYear, SettlementCalendar calendar) {}

  public record SettlementEstimate(LocalDate expectedSettlement, String warning) {}

  @PostMapping("/settlement-estimate")
  public SettlementEstimate settlement(
      @PathVariable long portfolioId, @RequestBody SettlementRequest request) {
    var date = request.calendar().expectedSettlement(request.tradeDate(), request.businessDays());
    return new SettlementEstimate(
        date, AnnualTaxOptimizer.settlementWarning(request.taxYear(), date, false));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public void invalid(IllegalArgumentException exception) {
    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
  }

  @PostMapping("/ledger-estimate")
  public LedgerTaxEstimateService.Estimate ledgerEstimate(
      @PathVariable long portfolioId, @RequestBody LedgerTaxEstimateService.Request request) {
    return ledger.estimate(portfolioId, request);
  }

  @PostMapping("/annual-plan")
  public AnnualTaxPlanningService.Result plan(
      @PathVariable long portfolioId, @RequestBody AnnualTaxPlanningService.Plan plan) {
    return service.plan(portfolioId, plan);
  }
}
