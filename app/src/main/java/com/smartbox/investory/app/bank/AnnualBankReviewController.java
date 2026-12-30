package com.smartbox.investory.app.bank;

import static com.smartbox.investory.app.bank.BankReviewEvidence.expectedCoverage;

import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.BookingClassification;
import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.Evidence;
import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.ExclusionSource;
import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.NormalizationExclusion;
import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.SpendingAssignment;
import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.config.TimeConfig;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.integrations.bank.BankStatementLedger.AccountRole;
import com.smartbox.investory.integrations.bank.BankStatementLedger.LedgerTransaction;
import com.smartbox.investory.integrations.bank.MBankStatementParser;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Breakdown;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.FundingPurpose;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.retirement.api.RetirementPlanApi;
import com.smartbox.investory.retirement.api.model.SimulationScenario;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.shared.portfolio.PortfolioContext;
import com.smartbox.investory.shared.portfolio.PortfolioContextReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.Year;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;
import org.springframework.web.util.UriComponentsBuilder;

@Controller
@RequestMapping("/portfolios/{profileId}/annual-bank-review/{year}")
public class AnnualBankReviewController {
  private static final String ESTIMATED_STAGING_BLOCKER =
      "Verify estimated allocations before staging historical spending";
  private final BankStatementLedger ledger;
  private final JdbcTemplate jdbc;
  private final AuthorizationService authorization;
  private final PortfolioContextReader portfolios;
  private final CurrencyConversion fx;
  private final BankReviewPlanningBridge planning;
  private final IncompleteBankReviewApprovals approvals;
  private final BankSpendingReview spendingReview;
  private final RetirementAnnualCostsApi annualCosts;
  private final BankFundingReview fundingReview;
  private final Clock clock;

  public AnnualBankReviewController(
      BankStatementLedger ledger,
      JdbcTemplate jdbc,
      AuthorizationService authorization,
      PortfolioContextReader portfolios,
      CurrencyConversion fx,
      BankReviewPlanningBridge planning,
      IncompleteBankReviewApprovals approvals,
      RetirementAnnualCostsApi annualCosts,
      BankFundingReview fundingReview) {
    this(
        ledger,
        jdbc,
        authorization,
        portfolios,
        fx,
        planning,
        approvals,
        annualCosts,
        fundingReview,
        Clock.system(TimeConfig.BUSINESS_ZONE));
  }

  @Autowired
  public AnnualBankReviewController(
      BankStatementLedger ledger,
      JdbcTemplate jdbc,
      AuthorizationService authorization,
      PortfolioContextReader portfolios,
      CurrencyConversion fx,
      BankReviewPlanningBridge planning,
      IncompleteBankReviewApprovals approvals,
      RetirementAnnualCostsApi annualCosts,
      BankFundingReview fundingReview,
      Clock clock) {
    this.ledger = ledger;
    this.jdbc = jdbc;
    this.authorization = authorization;
    this.portfolios = portfolios;
    this.fx = fx;
    this.planning = planning;
    this.approvals = approvals;
    this.spendingReview = new BankSpendingReview(jdbc);
    this.annualCosts = annualCosts;
    this.fundingReview = fundingReview;
    this.clock = clock;
  }

  @GetMapping
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public String review(
      @PathVariable long profileId,
      @PathVariable int year,
      @ModelAttribute("filter") ReviewFilter filter,
      @RequestParam(required = false) Long planId,
      @RequestParam(required = false) Integer budgetYear,
      @RequestParam(required = false) CurrencyType planningDisplayCurrency,
      @RequestParam(defaultValue = "false") boolean monthlyAverage,
      @RequestParam(defaultValue = "1") int page,
      Authentication authentication,
      Model model) {
    checkRead(profileId, authentication);
    var period = reviewYear(year);
    filter.validate();
    var rows = rows(profileId);
    var accounts = ledger.accounts(profileId);
    var coverage = coverage(profileId, period);
    var expected = expectedCoverage(accounts, coverage);
    var decisions = decisions(profileId);
    var report = report(year, rows, decisions, accounts, coverage);
    var unresolved = report.needsReview().size();
    var portfolio = portfolio(profileId);
    var exclusions = normalizationExclusions(profileId);
    var effectiveExclusions = effectiveExclusions(report, exclusions);
    var normalized = normalize(CurrencyType.PLN, report, exclusions.keySet());
    boolean canWrite = authorization.canWriteScoped(profileId, authentication);
    model.addAttribute("profileId", profileId);
    model.addAttribute("year", year);
    model.addAttribute("accounts", accounts);
    model.addAttribute("bankAccountRoles", AccountRole.values());
    model.addAttribute("expectedAccountCount", expected.size());
    model.addAttribute(
        "fullyCoveredAccountCount",
        expected.values().stream().filter(days -> days == period.length()).count());
    model.addAttribute("coveredDaysByAccount", coverage);
    var windows =
        ledger.verifiedStatementWindows(profileId, period.atDay(1), period.atDay(period.length()));
    model.addAttribute("bankCoverageWindows", windows);
    model.addAttribute(
        "lastVerifiedStatementDate",
        windows.stream()
            .map(BankStatementLedger.CoverageWindow::through)
            .max(LocalDate::compareTo)
            .orElse(null));
    var today = LocalDate.now(clock);
    var yearEnd = period.atDay(period.length());
    var cutoff = today.isBefore(yearEnd) ? today : yearEnd;
    model.addAttribute("comparisonCutoff", cutoff);
    model.addAttribute("daysInReviewYear", period.length());
    model.addAttribute("bankFlows", flowRows(report));
    model.addAttribute("plnFactual", report.annualBreakdowns().get(CurrencyType.PLN.name()));
    var chart =
        report.monthlyBreakdowns().stream()
            .filter(month -> month.currency().equals(CurrencyType.PLN.name()))
            .toList();
    model.addAttribute("bankMonthlyChart", chart);
    model.addAttribute(
        "bankMonthlyMax",
        chart.stream()
            .map(month -> month.flows().income().max(month.flows().spendingCash().abs()))
            .max(BigDecimal::compareTo)
            .orElse(BigDecimal.ONE)
            .max(BigDecimal.ONE));
    model.addAttribute("normalized", normalized);
    if (portfolio.baseCurrency() != CurrencyType.PLN) {
      model.addAttribute(
          "baseEquivalent", normalize(portfolio.baseCurrency(), report, exclusions.keySet()));
    }
    model.addAttribute("normalizedExcludedCount", effectiveExclusions.size());
    model.addAttribute(
        "normalizedIncludedCount", report.bookings().size() - effectiveExclusions.size());
    model.addAttribute("bankKinds", Kind.values());
    var rentalOptions = BankReviewEvidence.rentalOptions(jdbc, profileId);
    model.addAttribute("rentalOptions", rentalOptions);
    model.addAttribute(
        "rentalNames",
        rentalOptions.stream()
            .collect(
                Collectors.toMap(
                    BankReviewEvidence.RentalOption::id, BankReviewEvidence.RentalOption::name)));
    model.addAttribute("fundingPurposes", FundingPurpose.values());
    model.addAttribute(
        "bankDecisions",
        decisions.entrySet().stream()
            .collect(Collectors.toMap(entry -> rowKey(entry.getKey()), Map.Entry::getValue)));
    model.addAttribute("incompleteApprovals", approvals.history(profileId, year, authentication));
    boolean hasIncompleteCoverage =
        canWrite
            && approvals.hasIncompleteCoverage(
                year, expected, coverage.values().stream().anyMatch(days -> days > 0));
    boolean openDraft = hasIncompleteCoverage && approvals.hasDraft(profileId, year);
    model.addAttribute("canApproveIncomplete", openDraft);
    model.addAttribute("incompleteApprovalNeedsDraft", hasIncompleteCoverage && !openDraft);
    var assignments = spendingReview.assignments(profileId);
    var budgetBookings =
        report.bookings().stream()
            .filter(booking -> !booking.entry().bookingDate().isAfter(cutoff))
            .filter(booking -> !effectiveExclusions.containsKey(booking.entry().id()))
            .toList();
    model.addAttribute(
        "budgetUnclassified",
        budgetBookings.stream().filter(row -> row.kind() == Kind.REVIEW).count());
    model.addAttribute(
        "budgetUnassigned",
        budgetBookings.stream()
            .filter(
                booking -> BankSpendingReview.needsBudgetAssignment(report, booking, assignments))
            .count());
    model.addAttribute(
        "excludedUnclassified",
        report.needsReview().stream().filter(effectiveExclusions::containsKey).count());
    if (canWrite) {
      var spending =
          planningSpending(report, assignments, entry -> convert(entry, portfolio.localCurrency()));
      var planningBlockers =
          new ArrayList<>(planning.blockers(year, expected, unresolved, spending));
      if (hasEstimatedConsumption(report)) {
        planningBlockers.add(ESTIMATED_STAGING_BLOCKER);
      }
      model.addAttribute("planningBlockers", planningBlockers);
      if (planningBlockers.isEmpty() && spending != null) {
        model.addAttribute("planningSpending", BankReviewPlanningBridge.displayAmount(spending));
        model.addAttribute("planningCurrency", portfolio.localCurrency());
      }
    }
    model.addAttribute("unresolvedCount", unresolved);
    model.addAttribute("bookedCount", report.bookings().size());
    model.addAttribute(
        "ownedTransferCount",
        report.bookings().stream().filter(row -> row.kind() == Kind.OWNED_TRANSFER).count());
    model.addAttribute("bankCanWrite", canWrite);
    var categories = spendingReview.categories(profileId);
    var categoryNames =
        categories.stream()
            .collect(
                Collectors.toMap(
                    BankSpendingReview.Category::id, BankSpendingReview.Category::name));
    var scope = effectiveScope(filter, unresolved);
    model.addAttribute("unclassifiedOnly", scope == ReviewScope.NEEDS_CLASSIFICATION);
    model.addAttribute("reviewScope", scope.name());
    model.addAttribute("reviewScopes", ReviewScope.values());
    var recurring = normalizedRecurring(report, effectiveExclusions.keySet(), assignments);
    model.addAttribute("normalizedRecurring", recurring);
    model.addAttribute(
        "canApproveRecurringBaseline", recurring.approvable() && !hasEstimatedConsumption(report));
    boolean completeCoverage = approvals.hasCompleteCoverage(year, expected);
    boolean completeEligible =
        completeCoverage
            && !report.bookings().isEmpty()
            && unresolved == 0
            && normalized.totals() != null;
    boolean completeDraft = canWrite && completeEligible && approvals.hasDraft(profileId, year);
    model.addAttribute("canApproveComplete", completeDraft);
    model.addAttribute(
        "completeApprovalNeedsDraft", canWrite && completeEligible && !completeDraft);
    model.addAttribute("spendingCategories", categories);
    model.addAttribute("spendingCategoryNames", categoryNames);
    model.addAttribute("spendingTreatments", BankSpendingReview.Treatment.values());
    model.addAttribute(
        "externalRentalCash",
        BankRentalCoverage.read(jdbc, profileId, year).stream()
            .map(
                row -> {
                  var id = row.bookingId();
                  var item = row.item();
                  String status =
                      id == null
                          ? (item.estimated() ? "Estimate" : "External evidence")
                          : BankRentalCoverage.matches(
                                  item, item.coveredBy(), decisions.get(id), assignments.get(id))
                              ? "Replaced by booking"
                              : "Coverage needs review";
                  return new ExternalRentalCashRow(
                      item.holdingId(),
                      item.month(),
                      item.purpose().name(),
                      item.amount(),
                      item.currency(),
                      item.evidence(),
                      status);
                })
            .toList());
    model.addAttribute("ruleConflicts", spendingReview.importRuleConflicts(profileId, year));
    model.addAttribute("ruleExplanations", spendingReview.ruleExplanations(profileId, year));
    var adjustmentLinks = adjustmentLinks(profileId, rows, report);
    model.addAttribute("adjustmentLinks", adjustmentLinks);
    var activeRules =
        canWrite ? spendingReview.activeRules(profileId) : List.<BankSpendingReview.Rule>of();
    if (canWrite) {
      model.addAttribute("spendingRules", activeRules);
      model.addAttribute("ruleKinds", BankSpendingReview.RULE_KINDS);
      model.addAttribute("ruleDirections", BankSpendingReview.Direction.values());
      model.addAttribute("ruleModes", BankSpendingReview.MatchMode.values());
    }
    model.addAttribute("comparisonPlanId", planId);
    model.addAttribute(
        "historyBudgetYear",
        budgetYear != null && budgetYear >= 1900 && budgetYear <= 2200 ? budgetYear : null);
    model.addAttribute("historyCurrency", planningDisplayCurrency);
    model.addAttribute("historyMonthlyAverage", monthlyAverage);
    model.addAttribute("comparisonCurrency", portfolio.localCurrency());
    RetirementAnnualCostsApi.SpendingBudget fundingBudget = null;
    if (planId != null) {
      try {
        fundingBudget = annualCosts.findSpendingBudget(profileId, planId, year).orElse(null);
      } catch (RetirementPlanApi.PlanNotFoundException e) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Saved plan not found");
      }
    }
    if (fundingBudget != null
        || !rentalOptions.isEmpty()
        || report.bookings().stream()
            .anyMatch(
                row ->
                    switch (row.kind()) {
                      case BUSINESS_FUNDING,
                          RENTAL_RECEIPT,
                          RENTAL_COST,
                          RENTAL_REFUND,
                          RENTAL_REIMBURSEMENT,
                          MIXED_RENTAL_RECEIPT ->
                          true;
                      default -> false;
                    })) {
      model.addAttribute(
          "fundingSummary",
          fundingReview.read(
              profileId,
              year,
              portfolio.localCurrency(),
              !rentalOptions.isEmpty(),
              fundingBudget,
              report,
              decisions,
              assignments));
    }
    var matchingRows =
        matchingRows(year, rows, report, decisions, assignments, effectiveExclusions, filter);
    var scopeCounts = new EnumMap<ReviewScope, Long>(ReviewScope.class);
    for (var option : ReviewScope.values()) {
      scopeCounts.put(
          option,
          matchingRows.stream()
              .filter(row -> matchesScope(option, filter, row, report, assignments))
              .count());
    }
    model.addAttribute("scopeCounts", scopeCounts);
    var filtered = scopedRows(matchingRows, scope, filter, report, assignments);
    int pageSize = 75;
    int pageCount = Math.max(1, (filtered.size() + pageSize - 1) / pageSize);
    int activePage = Math.clamp(page, 1, pageCount);
    int fromIndex = (activePage - 1) * pageSize;
    model.addAttribute("reviewPage", activePage);
    model.addAttribute("reviewPageCount", pageCount);
    model.addAttribute("filteredRowKeys", filtered.stream().map(ReviewRow::key).toList());
    model.addAttribute(
        "splitRefundRows",
        report.adjustmentAllocations().entrySet().stream()
            .filter(entry -> entry.getValue().size() > 1)
            .map(entry -> rowKey(entry.getKey()))
            .collect(Collectors.toUnmodifiableSet()));
    var pageRows = filtered.subList(fromIndex, Math.min(fromIndex + pageSize, filtered.size()));
    model.addAttribute("bankRows", pageRows);
    model.addAttribute(
        "selectedRefundCredits",
        Boolean.TRUE.equals(filter.normalized())
                && (filter.spendingBucket() != null || filter.linkedCategoryId() != null)
            ? selectedRefundCredits(
                pageRows,
                scope,
                filter,
                report,
                assignments,
                planningDisplayCurrency == null ? CurrencyType.PLN : planningDisplayCurrency)
            : Map.of());
    model.addAttribute(
        "reviewGroups",
        reviewGroups(matchingRows, report, decisions, assignments, adjustmentLinks));
    if (canWrite) {
      model.addAttribute("activeRuleFilters", filterParams(filter));
      var ownedAccounts =
          accounts.stream()
              .filter(BankReviewEvidence::owned)
              .map(BankStatementLedger.Account::externalAccountId)
              .collect(Collectors.toUnmodifiableSet());
      model.addAttribute(
          "suggestions",
          BankReviewSuggestions.suggest(report, rows, decisions, ownedAccounts).entrySet().stream()
              .collect(Collectors.toMap(entry -> rowKey(entry.getKey()), Map.Entry::getValue)));
      model.addAttribute(
          "activeRuleGroups",
          activeRuleGroups(
              profileId,
              year,
              rows,
              filtered,
              scope,
              filter,
              report,
              decisions,
              assignments,
              activeRules,
              ownedAccountNumbers(profileId),
              effectiveExclusions.keySet()));
      model.addAttribute(
          "reviewYearClosed", BankReviewEvidence.closedYears(profileId, jdbc).contains(year));
    }
    return "annual-bank-review";
  }

  @GetMapping("/adjustment-originals")
  public ResponseEntity<List<AdjustmentOriginal>> searchAdjustmentOriginals(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam String booking,
      @RequestParam(defaultValue = "") String query,
      @RequestParam(required = false) String original,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    var period = reviewYear(year);
    var target = parseId(booking);
    var originalId = original == null ? null : parseId(original);
    String term = query.strip().toLowerCase(Locale.ROOT);
    if (term.length() > 120 || (originalId == null && term.length() < 2)) {
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(List.of());
    }
    var originals =
        jdbc.query(
            """
        WITH target AS (
          SELECT t.statement_id, t.source_ordinal, t.booking_date, a.currency, t.signed_amount
          FROM investory.bank_ledger_transaction t
          JOIN investory.bank_ledger_statement s ON s.id = t.statement_id
          JOIN investory.bank_ledger_account a ON a.id = s.account_id
          WHERE a.profile_id = ? AND t.statement_id = ? AND t.source_ordinal = ?
            AND t.booking_date BETWEEN ? AND ? AND t.signed_amount > 0
        )
        SELECT t.statement_id, t.source_ordinal, t.booking_date, t.signed_amount, a.currency,
               left(coalesce(nullif(t.title, ''), t.description), 120) AS label
        FROM investory.bank_review_decision d
        JOIN investory.bank_ledger_transaction t USING (statement_id, source_ordinal)
        JOIN investory.bank_ledger_statement s ON s.id = t.statement_id
        JOIN investory.bank_ledger_account a ON a.id = s.account_id
        JOIN target x ON a.currency = x.currency AND t.booking_date <= x.booking_date
        WHERE a.profile_id = ? AND d.kind IN ('SPENDING', 'RENTAL_COST')
          AND t.signed_amount <= -x.signed_amount
          AND CASE WHEN ?::bigint IS NOT NULL THEN t.statement_id = ? AND t.source_ordinal = ?
                   ELSE strpos(lower(concat_ws(' ', t.booking_date::text, t.signed_amount::text,
                                              t.title, t.description)), ?) > 0 END
          AND -t.signed_amount >= x.signed_amount + coalesce((
            SELECT sum(used.amount)
            FROM (
              SELECT split.amount, split.statement_id, split.source_ordinal
              FROM investory.bank_review_adjustment_allocation split
              WHERE split.original_statement_id = t.statement_id
                AND split.original_source_ordinal = t.source_ordinal
              UNION ALL
              SELECT adjustment.signed_amount, linked.statement_id, linked.source_ordinal
              FROM investory.bank_review_decision linked
              JOIN investory.bank_ledger_transaction adjustment USING (statement_id, source_ordinal)
              WHERE linked.related_statement_id = t.statement_id
                AND linked.related_source_ordinal = t.source_ordinal
                AND linked.kind IN ('REFUND', 'REIMBURSEMENT', 'REVERSAL')
                AND NOT EXISTS (SELECT 1 FROM investory.bank_review_adjustment_allocation split
                     WHERE split.statement_id = linked.statement_id AND split.source_ordinal = linked.source_ordinal)
            ) used
            WHERE (used.statement_id, used.source_ordinal) <> (x.statement_id, x.source_ordinal)
          ), 0)
        ORDER BY t.booking_date DESC, t.statement_id DESC, t.source_ordinal DESC
        LIMIT 20
        """,
            (rs, index) ->
                new AdjustmentOriginal(
                    rowKey(new EntryId(rs.getLong("statement_id"), rs.getInt("source_ordinal"))),
                    rs.getDate("booking_date")
                        + " "
                        + rs.getBigDecimal("signed_amount").toPlainString()
                        + " "
                        + rs.getString("currency")
                        + " "
                        + rs.getString("label")),
            profileId,
            target.statementId(),
            target.sourceOrdinal(),
            period.atDay(1),
            period.atDay(period.length()),
            profileId,
            originalId == null ? null : originalId.statementId(),
            originalId == null ? null : originalId.statementId(),
            originalId == null ? null : originalId.sourceOrdinal(),
            term);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(originals);
  }

  @PostMapping("/approve-incomplete")
  @Transactional(isolation = Isolation.REPEATABLE_READ)
  public String approveIncomplete(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam String reason,
      Authentication authentication) {
    if (authentication == null) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    checkWrite(profileId, authentication);
    approvals.approve(
        profileId, year, reason.strip(), authentication, evidence(profileId, year, false));
    return redirect(profileId, year) + "#incomplete-approvals";
  }

  @PostMapping("/approve-complete")
  @Transactional(isolation = Isolation.REPEATABLE_READ)
  public String approveComplete(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam String reason,
      @RequestParam(defaultValue = "false") boolean allAccountsConfirmed,
      @RequestParam(defaultValue = "false") boolean approveBaseline,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    if (authentication == null || !allAccountsConfirmed) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Confirm the full account scope before approval");
    }
    approvals.approveComplete(
        profileId,
        year,
        reason.strip(),
        authentication,
        evidence(profileId, year, approveBaseline));
    return redirect(profileId, year) + "#incomplete-approvals";
  }

  private Evidence evidence(long profileId, int year, boolean approveBaseline) {
    var period = reviewYear(year);
    var coverage = coverage(profileId, period);
    var accounts = ledger.accounts(profileId);
    var decisions = decisions(profileId);
    var report = report(year, rows(profileId), decisions, accounts, coverage);
    var exclusions = normalizationExclusions(profileId);
    var effectiveExclusions = effectiveExclusions(report, exclusions);
    var normalized = normalize(CurrencyType.PLN, report, exclusions.keySet());
    var assignments = spendingReview.assignments(profileId);
    var categoryNames =
        spendingReview.categories(profileId).stream()
            .collect(
                Collectors.toMap(
                    BankSpendingReview.Category::id, BankSpendingReview.Category::name));
    var recurring = normalizedRecurring(report, effectiveExclusions.keySet(), assignments);
    if (approveBaseline && (!recurring.approvable() || hasEstimatedConsumption(report))) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Resolve budget treatments, estimates and FX gaps before approving a recurring baseline.");
    }
    var classifications =
        report.bookings().stream()
            .collect(
                Collectors.groupingBy(
                    AnnualBankCashFlows.ClassifiedBooking::kind, Collectors.counting()));
    var statementIds =
        report.bookings().stream()
            .map(booking -> booking.entry().id().statementId())
            .distinct()
            .sorted()
            .toList();
    var singleOriginals = report.adjustmentOriginals();
    return new Evidence(
        expectedCoverage(accounts, coverage),
        report.needsReview().size(),
        report.totals(),
        normalized.currency().name(),
        normalized.totals(),
        normalized.unavailable(),
        classifications,
        statementIds,
        ledger.statementCoverageWindows(profileId, period.atDay(1), period.atDay(period.length())),
        effectiveExclusions.values().stream().toList(),
        report.bookings().stream()
            .map(
                booking ->
                    new BookingClassification(
                        booking.entry().id(),
                        booking.kind(),
                        singleOriginals.get(booking.entry().id()),
                        report
                            .adjustmentAllocations()
                            .getOrDefault(booking.entry().id(), Map.of())
                            .entrySet()
                            .stream()
                            .map(
                                part ->
                                    new AnnualBankCashFlows.Allocation(
                                        part.getKey(), part.getValue()))
                            .toList()))
            .toList(),
        report.bookings().stream()
            .flatMap(
                booking -> {
                  var id = booking.entry().id();
                  var originals = report.adjustmentAllocations().get(id);
                  return (originals == null
                          ? java.util.stream.Stream.of(id)
                          : originals.keySet().stream())
                      .map(assignments::get)
                      .filter(
                          assignment ->
                              assignment != null
                                  && (assignment.categoryId() != null
                                      || assignment.treatment() != null))
                      .map(
                          assignment ->
                              new SpendingAssignment(
                                  id,
                                  assignment.categoryId(),
                                  assignment.categoryId() == null
                                      ? null
                                      : categoryNames.get(assignment.categoryId()),
                                  assignment.treatment() == null
                                      ? null
                                      : assignment.treatment().name(),
                                  assignment.ruleId()));
                })
            .toList(),
        approveBaseline ? recurring.amount() : null);
  }

  @PostMapping("/planning-draft")
  @Transactional(isolation = Isolation.REPEATABLE_READ)
  public String stagePlanningDraft(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam BigDecimal core,
      @RequestParam BigDecimal discretionary,
      @RequestParam(defaultValue = "false") boolean allAccountsConfirmed,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    if (!allAccountsConfirmed) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Confirm the review coverage first");
    }
    var period = reviewYear(year);
    var coverage = coverage(profileId, period);
    var report = report(profileId, year, coverage);
    if (hasEstimatedConsumption(report)) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, ESTIMATED_STAGING_BLOCKER);
    }
    var currency = portfolio(profileId).localCurrency();
    planning.stage(
        profileId,
        year,
        expectedCoverage(ledger.accounts(profileId), coverage),
        report.needsReview().size(),
        planningSpending(
            report, spendingReview.assignments(profileId), entry -> convert(entry, currency)),
        core,
        discretionary,
        ledger.statementCoverageWindows(profileId, period.atDay(1), period.atDay(period.length())));
    return "redirect:/portfolios/" + profileId + "/simulation/timeline/" + year;
  }

  @PostMapping("/accounts")
  public String register(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam String account,
      @RequestParam String currency,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    try {
      ledger.registerAccount(profileId, account, currency);
    } catch (IllegalArgumentException | DataIntegrityViolationException e) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Bank account could not be registered");
    }
    return redirect(profileId, year);
  }

  @PostMapping("/statements/preview")
  public ResponseEntity<?> previewStatement(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam(required = false) Long accountId,
      @RequestParam MultipartFile file,
      Authentication authentication)
      throws IOException {
    checkWrite(profileId, authentication);
    reviewYear(year);
    try {
      return ResponseEntity.ok()
          .cacheControl(CacheControl.noStore())
          .body(ledger.previewImport(profileId, accountId, file.getBytes()));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest()
          .cacheControl(CacheControl.noStore())
          .body(Map.of("conflict", e.getMessage()));
    }
  }

  @PostMapping("/statements")
  @Transactional
  public String upload(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam(required = false) Long accountId,
      @RequestParam MultipartFile file,
      @RequestParam(required = false) String previewRevision,
      @RequestParam(required = false) Long planId,
      @RequestParam(required = false) SimulationScenario selectedScenario,
      Authentication authentication,
      RedirectAttributes redirect)
      throws IOException {
    if (previewRevision == null || previewRevision.isBlank()) {
      checkWrite(profileId, authentication);
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Preview the statement before importing");
    }
    return importStatement(
        profileId,
        year,
        accountId,
        file,
        previewRevision,
        planId,
        selectedScenario,
        authentication,
        redirect);
  }

  private String importStatement(
      long profileId,
      int year,
      Long accountId,
      MultipartFile file,
      String previewRevision,
      Long planId,
      SimulationScenario selectedScenario,
      Authentication authentication,
      RedirectAttributes redirect)
      throws IOException {
    checkWrite(profileId, authentication);
    var period = reviewYear(year);
    var target = spendingRedirect(profileId, year, planId);
    if (selectedScenario != null) {
      target += (planId == null ? "?" : "&") + "selectedScenario=" + selectedScenario;
    }
    target += "#bank-import";
    try {
      BankStatementLedger.ImportResult result;
      if (previewRevision == null) {
        result = ledger.importWithStatus(profileId, accountId, file.getBytes());
      } else {
        var attempt = ledger.confirmImport(profileId, accountId, file.getBytes(), previewRevision);
        if (attempt.updatedPreview() != null) {
          redirect.addFlashAttribute("bankStaleImportPreview", attempt.updatedPreview());
          return target;
        }
        result = attempt.result();
      }
      int ruleConflicts = 0;
      long closedYearBookings = 0;
      if (result.newBookings() > 0) {
        var all = rows(profileId);
        var saved = decisions(profileId);
        var accounts = ledger.accounts(profileId);
        var kinds = new HashMap<EntryId, Kind>();
        var closed = BankReviewEvidence.closedYears(profileId, jdbc);
        var newRows =
            all.stream()
                .filter(row -> row.statementId() == result.statementId())
                .filter(row -> !closed.contains(row.transaction().bookingDate().getYear()))
                .toList();
        closedYearBookings = result.newBookings() - newRows.size();
        newRows.stream()
            .map(row -> row.transaction().bookingDate().getYear())
            .distinct()
            .forEach(
                bookingYear ->
                    kinds.putAll(
                        BankSpendingReview.bookingKinds(
                            report(
                                bookingYear,
                                all,
                                saved,
                                accounts,
                                coverage(profileId, Year.of(bookingYear))))));
        ruleConflicts =
            spendingReview.applyRules(
                profileId,
                result.statementId(),
                newRows,
                kinds,
                saved,
                ownedAccountNumbers(profileId),
                normalizationExclusions(profileId).keySet(),
                authentication.getName());
      }
      var assignments = spendingReview.assignments(profileId);
      var current = report(profileId, year, coverage(profileId, period));
      var applied =
          assignments.entrySet().stream()
              .filter(
                  entry ->
                      entry.getKey().statementId() == result.statementId()
                          && entry.getValue().ruleId() != null)
              .map(Map.Entry::getKey)
              .collect(Collectors.toCollection(HashSet::new));
      decisions(profileId)
          .forEach(
              (id, decision) -> {
                if (id.statementId() == result.statementId() && decision.spendingRuleId() != null) {
                  applied.add(id);
                }
              });
      long transfers =
          current.bookings().stream()
              .filter(booking -> booking.entry().id().statementId() == result.statementId())
              .filter(
                  booking ->
                      booking.kind() == Kind.OWNED_TRANSFER
                          || booking.kind() == Kind.INVESTMENT_FUNDING)
              .count();
      var excluded = current.effectiveExclusions(normalizationExclusions(profileId).keySet());
      var needsClassification =
          current.needsReview().stream().filter(id -> !excluded.contains(id)).count();
      var needsLinks =
          current.bookings().stream()
              .filter(booking -> !excluded.contains(booking.entry().id()))
              .filter(
                  booking ->
                      BankSpendingReview.needsBudgetAssignment(current, booking, assignments))
              .count();
      redirect.addFlashAttribute(
          "bankImportResult",
          new ImportFeedback(
              result,
              applied.size(),
              transfers,
              needsClassification,
              needsLinks,
              ruleConflicts,
              closedYearBookings));
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
    }
    return target;
  }

  public String upload(
      long profileId, int year, long accountId, MultipartFile file, Authentication authentication)
      throws IOException {
    return importStatement(
        profileId,
        year,
        accountId,
        file,
        null,
        null,
        null,
        authentication,
        new RedirectAttributesModelMap());
  }

  @PostMapping("/accounts/{accountId}/settings")
  public String configureAccount(
      @PathVariable long profileId,
      @PathVariable int year,
      @PathVariable long accountId,
      @RequestParam(required = false) String displayName,
      @RequestParam(required = false) AccountRole role,
      @RequestParam(defaultValue = "false") boolean expectsStatements,
      @RequestParam(required = false) Long planId,
      Authentication authentication,
      RedirectAttributes redirect) {
    checkWrite(profileId, authentication);
    reviewYear(year);
    try {
      ledger.configureAccount(profileId, accountId, displayName, role, expectsStatements);
    } catch (IllegalArgumentException e) {
      redirect.addFlashAttribute("bankAccountError", e.getMessage());
    }
    return spendingRedirect(profileId, year, planId) + "#bank-coverage";
  }

  @PostMapping("/spending-assignments")
  @Transactional(isolation = Isolation.REPEATABLE_READ)
  public String assignSpendingForm(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam(defaultValue = "") List<String> selected,
      @RequestParam(required = false) Long categoryId,
      @RequestParam(required = false) BankSpendingReview.Treatment treatment,
      @RequestParam(required = false) Long planId,
      @ModelAttribute("filter") ReviewFilter filter,
      Authentication authentication,
      RedirectAttributes redirect) {
    try {
      return withFilters(
          assignSpending(profileId, year, selected, categoryId, treatment, planId, authentication),
          filter);
    } catch (ResponseStatusException e) {
      if (e.getStatusCode() != HttpStatus.BAD_REQUEST) throw e;
      redirect.addFlashAttribute("bankReviewError", e.getReason());
      return withFilters(spendingRedirect(profileId, year, planId), filter);
    }
  }

  public String assignSpending(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam List<String> selected,
      @RequestParam(required = false) Long categoryId,
      @RequestParam(required = false) BankSpendingReview.Treatment treatment,
      @RequestParam(required = false) Long planId,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    requireOpenDecisionYear(profileId, year);
    var report = report(profileId, year, coverage(profileId, reviewYear(year)));
    var spending =
        report.bookings().stream()
            .filter(row -> row.kind() == Kind.SPENDING || row.kind() == Kind.ESTIMATED_ALLOCATION)
            .map(row -> row.entry().id())
            .collect(Collectors.toUnmodifiableSet());
    var entries = selected.stream().map(AnnualBankReviewController::parseId).distinct().toList();
    if (entries.isEmpty() || !spending.containsAll(entries)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Select spending or confirmed allocation rows from this review year");
    }
    try {
      spendingReview.assign(profileId, entries, categoryId, treatment);
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
    }
    return spendingRedirect(profileId, year, planId);
  }

  @PostMapping("/spending-categories")
  public String createSpendingCategory(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam String name,
      @RequestParam(required = false) Long planId,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    reviewYear(year);
    try {
      spendingReview.createCategory(profileId, name);
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
    }
    return spendingRedirect(profileId, year, planId);
  }

  @PostMapping("/spending-rules")
  @Transactional(isolation = Isolation.SERIALIZABLE)
  public String createSpendingRule(
      @PathVariable long profileId,
      @PathVariable int year,
      @ModelAttribute BankSpendingReview.RuleForm rule,
      @RequestParam(required = false) Long planId,
      Authentication authentication,
      RedirectAttributes redirect) {
    checkWrite(profileId, authentication);
    reviewYear(year);
    try {
      spendingReview.createRule(profileId, rule);
      redirect.addFlashAttribute("bankRuleNotice", "Rule saved for future imports only");
    } catch (IllegalArgumentException e) {
      redirect.addFlashAttribute("bankRuleError", e.getMessage());
      redirect.addFlashAttribute("ruleDraft", rule);
    }
    return spendingRedirect(profileId, year, planId) + "#bank-spending-rules-title";
  }

  @PostMapping("/spending-rules/{ruleId}/disable")
  public String disableSpendingRule(
      @PathVariable long profileId,
      @PathVariable int year,
      @PathVariable long ruleId,
      @RequestParam(required = false) Long planId,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    reviewYear(year);
    if (!spendingReview.disableRule(profileId, ruleId)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Spending rule not found");
    }
    return spendingRedirect(profileId, year, planId);
  }

  @PostMapping("/spending-rules/retrospective")
  @Transactional(isolation = Isolation.SERIALIZABLE)
  public String retrospectiveRule(
      @PathVariable long profileId,
      @PathVariable int year,
      @ModelAttribute BankSpendingReview.RuleForm rule,
      @RequestParam(required = false) String revision,
      @RequestParam(defaultValue = "false") boolean remember,
      @RequestParam(required = false) Long planId,
      Authentication authentication,
      RedirectAttributes redirect) {
    checkWrite(profileId, authentication);
    var period = reviewYear(year);
    redirect.addFlashAttribute("ruleDraft", rule);
    try {
      var draft = spendingReview.draftRule(profileId, rule);
      var allRows = rows(profileId);
      var saved = decisions(profileId);
      var report =
          report(year, allRows, saved, ledger.accounts(profileId), coverage(profileId, period));
      var preview =
          BankSpendingReview.preview(
              profileId,
              year,
              draft,
              allRows,
              report,
              saved,
              spendingReview.assignments(profileId),
              spendingReview.activeRules(profileId),
              ownedAccountNumbers(profileId),
              normalizationExclusions(profileId).keySet());
      if (revision == null) {
        redirect.addFlashAttribute("rulePreview", preview);
      } else if (!revision.equals(preview.revision())) {
        redirect.addFlashAttribute("rulePreview", preview);
        redirect.addFlashAttribute(
            "bankRuleError", "Matches changed. Check the refreshed preview before applying.");
      } else {
        requireOpenReviewYear(profileId, year);
        spendingReview.applyPreview(profileId, preview, remember, authentication.getName());
        redirect.addFlashAttribute(
            "bankRuleNotice", "Rule applied to " + preview.matches().size() + " bookings");
      }
    } catch (IllegalArgumentException e) {
      TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
      redirect.addFlashAttribute("bankRuleError", e.getMessage());
      redirect.addFlashAttribute("ruleDraft", rule);
    }
    return spendingRedirect(profileId, year, planId) + "#bank-spending-rules-title";
  }

  @PostMapping("/review/accept-rule-group")
  @Transactional(isolation = Isolation.SERIALIZABLE)
  public String acceptRuleGroup(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam String revision,
      @RequestParam(required = false) Long planId,
      @ModelAttribute("filter") ReviewFilter filter,
      Authentication authentication,
      RedirectAttributes redirect) {
    checkWrite(profileId, authentication);
    filter.validate();
    var period = reviewYear(year);
    if (BankReviewEvidence.closedYears(profileId, jdbc).contains(year)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "This Planning year is closed");
    }
    var rows = rows(profileId);
    var decisions = decisions(profileId);
    var report =
        report(year, rows, decisions, ledger.accounts(profileId), coverage(profileId, period));
    var assignments = spendingReview.assignments(profileId);
    var exclusions = effectiveExclusions(report, normalizationExclusions(profileId));
    var scope = effectiveScope(filter, report.needsReview().size());
    var matched = matchingRows(year, rows, report, decisions, assignments, exclusions, filter);
    var filtered = scopedRows(matched, scope, filter, report, assignments);
    var groups =
        activeRuleGroups(
            profileId,
            year,
            rows,
            filtered,
            scope,
            filter,
            report,
            decisions,
            assignments,
            spendingReview.activeRules(profileId),
            ownedAccountNumbers(profileId),
            exclusions.keySet());
    var matching =
        groups.stream()
            .filter(group -> revision.equals(group.revision()) && !group.eligible().isEmpty())
            .findFirst();
    if (matching.isEmpty()) {
      redirect.addFlashAttribute(
          "bankReviewError", "This group changed. Check the updated preview before accepting.");
    } else {
      var group = matching.orElseThrow();
      spendingReview.applyActiveReview(profileId, group, authentication.getName());
      redirect.addFlashAttribute(
          "bankReviewNotice", "Rule applied to " + group.eligible().size() + " bookings");
    }
    return withFilters(spendingRedirect(profileId, year, planId), filter);
  }

  private void requireOpenReviewYear(long profileId, int year) {
    if (BankReviewEvidence.closedYears(profileId, jdbc).contains(year)) {
      throw new IllegalArgumentException(
          "This Planning year is closed. Reopen it before changing classifications.");
    }
  }

  private void requireOpenDecisionYear(long profileId, int year) {
    try {
      requireOpenReviewYear(profileId, year);
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
    }
  }

  @PostMapping("/spending-rules/suggest")
  public String suggestRule(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam(defaultValue = "") List<String> selected,
      @RequestParam(required = false) Long planId,
      Authentication authentication,
      RedirectAttributes redirect) {
    checkWrite(profileId, authentication);
    reviewYear(year);
    var rows = rows(profileId);
    try {
      var ids = Set.copyOf(selectedInYear(selected, bookingYears(rows), year));
      var sample =
          rows.stream()
              .filter(row -> ids.contains(new EntryId(row.statementId(), row.sourceOrdinal())))
              .toList();
      redirect.addFlashAttribute("ruleDraft", BankSpendingReview.suggestRule(sample));
      redirect.addFlashAttribute(
          "bankRuleNotice",
          "Rule draft from common selection. Review its conditions and choose outputs.");
    } catch (IllegalArgumentException | ResponseStatusException e) {
      redirect.addFlashAttribute(
          "bankRuleError",
          e instanceof ResponseStatusException failure ? failure.getReason() : e.getMessage());
    }
    return spendingRedirect(profileId, year, planId) + "#bank-spending-rules-title";
  }

  @PostMapping("/decisions")
  @Transactional(isolation = Isolation.SERIALIZABLE)
  public String classifyForm(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam(defaultValue = "") List<String> selected,
      @RequestParam String classification,
      @RequestParam(required = false) String related,
      @RequestParam(required = false) Long planId,
      @ModelAttribute("filter") ReviewFilter filter,
      Authentication authentication,
      RedirectAttributes redirect) {
    try {
      return withFilters(
          classify(profileId, year, selected, classification, related, planId, authentication),
          filter);
    } catch (ResponseStatusException e) {
      if (e.getStatusCode() != HttpStatus.BAD_REQUEST) throw e;
      redirect.addFlashAttribute("bankReviewError", e.getReason());
      return withFilters(spendingRedirect(profileId, year, planId), filter);
    }
  }

  @PostMapping("/review")
  @Transactional(isolation = Isolation.SERIALIZABLE)
  public String saveReview(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam(defaultValue = "") List<String> selected,
      @RequestParam(defaultValue = "") String classification,
      @RequestParam(required = false) String related,
      @RequestParam(required = false) Long classificationRentalAssetId,
      @RequestParam(required = false) FundingPurpose classificationFundingPurpose,
      @RequestParam(required = false) Long transferAccountId,
      @RequestParam(defaultValue = "false") boolean saveAssignment,
      @RequestParam(required = false) Long categoryId,
      @RequestParam(required = false) BankSpendingReview.Treatment treatment,
      @RequestParam(defaultValue = "false") boolean rememberRule,
      @RequestParam(required = false) BigDecimal minimumRuleAmount,
      @RequestParam(required = false) String exceptionReason,
      @RequestParam(required = false) Long planId,
      @ModelAttribute("filter") ReviewFilter filter,
      Authentication authentication,
      RedirectAttributes redirect) {
    checkWrite(profileId, authentication);
    filter.validate();
    reviewYear(year);
    String target = withFilters(spendingRedirect(profileId, year, planId), filter);
    try {
      requireOpenReviewYear(profileId, year);
      if ("REVIEW".equals(classification)) {
        throw new IllegalArgumentException("Unknown purpose leaves transactions unchanged.");
      }
      boolean spendingPurpose =
          classification.isBlank()
              || classification.equals("SPENDING")
              || classification.equals("ESTIMATED_ALLOCATION");
      saveAssignment &= spendingPurpose;
      if ("SPENDING".equals(classification)) {
        if (treatment == null
            || (treatment == BankSpendingReview.Treatment.RECURRING && categoryId == null)) {
          throw new IllegalArgumentException(
              "Choose recurring or annual spending and its category when required.");
        }
        saveAssignment = true;
      }
      if (classification.isBlank() && !saveAssignment) {
        throw new IllegalArgumentException("Choose a classification or select Save spending link");
      }
      boolean adjustment = Set.of("REFUND", "REIMBURSEMENT", "REVERSAL").contains(classification);
      boolean rental = Set.of("RENTAL_RECEIPT", "RENTAL_COST").contains(classification);
      boolean exceptional = "EXCEPTIONAL".equals(classification);
      if (exceptional && (exceptionReason == null || exceptionReason.isBlank())) {
        throw new IllegalArgumentException("Enter an exclusion reason for exceptional cash.");
      }
      if (transferAccountId != null
          && Set.of("INVESTMENT_FUNDING", "ESTIMATED_ALLOCATION").contains(classification)) {
        verifyTransferDestination(profileId, year, selected, transferAccountId);
      }
      if (!classification.isBlank()) {
        classify(
            profileId,
            year,
            selected,
            classification,
            adjustment ? related : null,
            planId,
            authentication,
            rental ? classificationRentalAssetId : null,
            "BUSINESS_FUNDING".equals(classification) ? classificationFundingPurpose : null);
      }
      if (saveAssignment) {
        assignSpending(profileId, year, selected, categoryId, treatment, planId, authentication);
      }
      if (exceptional) {
        decideNormalization(
            profileId, year, selected, true, exceptionReason, planId, authentication);
      }
      if (rememberRule && spendingPurpose) {
        if (!saveAssignment || treatment == null || selected.isEmpty()) {
          throw new IllegalArgumentException("Save a budget treatment before remembering a group.");
        }
        var ids =
            selected.stream()
                .map(AnnualBankReviewController::parseId)
                .collect(Collectors.toUnmodifiableSet());
        var source =
            rows(profileId).stream()
                .filter(row -> ids.contains(new EntryId(row.statementId(), row.sourceOrdinal())))
                .toList();
        var report = report(profileId, year, coverage(profileId, reviewYear(year)));
        if (report.bookings().stream()
                .filter(row -> ids.contains(row.entry().id()) && row.kind() == Kind.SPENDING)
                .count()
            != ids.size()) {
          throw new IllegalArgumentException(
              "Only spending to an external counterparty can seed an import rule");
        }
        spendingReview.createRule(
            profileId,
            BankSpendingReview.exactGroupRule(
                source, categoryId, treatment, minimumRuleAmount, ownedAccountNumbers(profileId)));
      }
      redirect.addFlashAttribute("bankReviewNotice", "Review saved");
    } catch (ResponseStatusException e) {
      if (e.getStatusCode() != HttpStatus.BAD_REQUEST) throw e;
      TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
      redirect.addFlashAttribute("bankReviewError", e.getReason());
    } catch (IllegalArgumentException e) {
      TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
      redirect.addFlashAttribute("bankReviewError", e.getMessage());
    }
    return target;
  }

  private Set<String> ownedAccountNumbers(long profileId) {
    return ledger.accounts(profileId).stream()
        .filter(BankReviewEvidence::owned)
        .map(BankStatementLedger.Account::externalAccountId)
        .map(MBankStatementParser::counterpartyAccount)
        .collect(Collectors.toUnmodifiableSet());
  }

  private void verifyTransferDestination(
      long profileId, int year, List<String> selected, long transferAccountId) {
    var destination =
        ledger.accounts(profileId).stream()
            .filter(account -> account.id() == transferAccountId)
            .map(BankStatementLedger.Account::externalAccountId)
            .findFirst()
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "Choose a registered destination in this portfolio."));
    var rows = rows(profileId);
    var ids = selectedInYear(selected, bookingYears(rows), year);
    if (rows.stream()
            .filter(row -> ids.contains(new EntryId(row.statementId(), row.sourceOrdinal())))
            .map(row -> row.transaction().counterpartyAccount())
            .filter(destination::equals)
            .count()
        != ids.size()) {
      throw new IllegalArgumentException("The selected destination does not match every booking.");
    }
  }

  public String classify(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam List<String> selected,
      @RequestParam String classification,
      @RequestParam(required = false) String related,
      @RequestParam(required = false) Long planId,
      Authentication authentication) {
    return classify(
        profileId, year, selected, classification, related, planId, authentication, null, null);
  }

  private String classify(
      long profileId,
      int year,
      List<String> selected,
      String classification,
      String related,
      Long planId,
      Authentication authentication,
      Long rentalAssetId,
      FundingPurpose purpose) {
    checkWrite(profileId, authentication);
    requireOpenDecisionYear(profileId, year);
    var allRows = rows(profileId);
    var owned = bookingYears(allRows);
    EntryId original = related == null || related.isBlank() ? null : parseId(related);
    if (original != null && !owned.containsKey(original)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Related bank row is not available");
    }
    var ids = selectedInYear(selected, owned, year);
    var savedDecisions = decisions(profileId);
    if (java.util.Arrays.stream(Kind.values())
            .anyMatch(kind -> kind.auditedAdjustment() && kind.name().equals(classification))
        || ids.stream()
            .map(savedDecisions::get)
            .anyMatch(decision -> decision != null && decision.kind().auditedAdjustment())) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Use an audited manifest to confirm or replace this adjustment");
    }
    if (ids.stream()
        .map(savedDecisions::get)
        .anyMatch(decision -> decision != null && decision.estimateCoverageAccountId() != null)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Use an audited manifest to review an anchored card top-up");
    }
    if (Kind.ESTIMATED_WITHDRAWAL.name().equals(classification)
        || ids.stream()
            .map(savedDecisions::get)
            .anyMatch(
                decision -> decision != null && decision.kind() == Kind.ESTIMATED_WITHDRAWAL)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Use an audited manifest to confirm or replace a withdrawal estimate");
    }
    if (ids.stream()
        .map(savedDecisions::get)
        .anyMatch(decision -> decision != null && decision.kind() == Kind.COMPENSATION)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Confirmed compensation groups cannot be changed one row at a time");
    }
    boolean replacesAdjustment =
        ids.stream()
            .map(savedDecisions::get)
            .anyMatch(decision -> decision != null && decision.originals().findAny().isPresent());
    if (replacesAdjustment) {
      var existing =
          report(
              year,
              allRows,
              savedDecisions,
              ledger.accounts(profileId),
              coverage(profileId, reviewYear(year)));
      checkAdjustmentFamily(profileId, owned, existing.linkedBookings(Set.copyOf(ids)));
    }
    if (classification.equals("RESET")) {
      checkLinkedOriginals(ids, savedDecisions);
      for (EntryId id : ids) {
        jdbc.update(
            "DELETE FROM investory.bank_review_decision WHERE statement_id = ? AND source_ordinal = ?",
            id.statementId(),
            id.sourceOrdinal());
      }
      return spendingRedirect(profileId, year, planId);
    }
    Kind kind;
    try {
      kind = Kind.valueOf(classification);
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown review classification");
    }
    if (kind == Kind.COVERED_CARD_TOP_UP) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Card top-up coverage is determined from destination evidence");
    }
    boolean adjustment = kind == Kind.REFUND || kind == Kind.REIMBURSEMENT || kind == Kind.REVERSAL;
    if (!kind.acceptsRentalAsset(rentalAssetId)
        || (kind == Kind.BUSINESS_FUNDING) != (purpose != null)
        || (rentalAssetId != null
            && !BankReviewEvidence.rentalAvailable(jdbc, profileId, rentalAssetId))) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Select a portfolio holding for a rental receipt or a purpose for business funding. A rental operating cost may be unallocated.");
    }
    if (kind == Kind.OWNED_TRANSFER
        || kind == Kind.COMPENSATION
        || adjustment != (original != null)
        || (adjustment && ids.size() != 1)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Select one row and its original for an adjustment");
    }
    if (kind != Kind.SPENDING) checkLinkedOriginals(ids, savedDecisions);
    var projected = new HashMap<>(savedDecisions);
    ids.forEach(
        id -> projected.put(id, new Decision(kind, original, List.of(), rentalAssetId, purpose)));
    var accounts = ledger.accounts(profileId);
    var coverage = coverage(profileId, reviewYear(year));
    if ((kind == Kind.SPENDING
            || kind.rental()
            || kind == Kind.BUSINESS_FUNDING
            || kind == Kind.CASH_WITHDRAWAL)
        && report(year, allRows, savedDecisions, accounts, coverage).bookings().stream()
            .anyMatch(row -> ids.contains(row.entry().id()) && row.kind() == Kind.OWNED_TRANSFER)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          kind == Kind.SPENDING
              ? "Matched owned transfers are not spending"
              : "Matched owned transfers cannot be reclassified individually");
    }
    var effective = report(year, allRows, projected, accounts, coverage);
    if (effective.bookings().stream()
        .filter(row -> ids.contains(row.entry().id()))
        .anyMatch(row -> row.kind() != kind && !(adjustment && row.kind() == Kind.RENTAL_REFUND))) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          adjustment
              ? "Choose an earlier purchase or rental cost in the same currency and verify the remaining adjustment amount."
              : "The selected bookings do not qualify for that classification. Check their signs and account details.");
    }
    if (adjustment) {
      checkAdjustmentFamily(profileId, owned, effective.linkedBookings(Set.copyOf(ids)));
      if (report(year, allRows, savedDecisions, accounts, coverage)
          .adjustmentAllocations()
          .keySet()
          .stream()
          .anyMatch(
              id -> !ids.contains(id) && !effective.adjustmentAllocations().containsKey(id))) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST,
            "This would invalidate an existing adjustment. Review the other linked bookings first.");
      }
    }
    for (EntryId id : ids) {
      BankReviewEvidence.saveDecision(jdbc, id, projected.get(id));
    }
    return spendingRedirect(profileId, year, planId);
  }

  private void checkAdjustmentFamily(
      long profileId, Map<EntryId, Integer> years, Set<EntryId> family) {
    var closed = BankReviewEvidence.closedYears(profileId, jdbc);
    if (family.stream().map(years::get).anyMatch(closed::contains)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "An adjustment would affect a closed planning year");
    }
    if (BankReviewEvidence.normalizationExclusionIds(profileId, jdbc).stream()
        .anyMatch(family::contains)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Review the linked normalization exclusion before changing this adjustment");
    }
  }

  @PostMapping("/normalization")
  @Transactional
  public String decideNormalizationForm(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam(defaultValue = "") List<String> selected,
      @RequestParam boolean excluded,
      @RequestParam(required = false) String normalizationReason,
      @RequestParam(required = false) Long planId,
      @ModelAttribute("filter") ReviewFilter filter,
      Authentication authentication,
      RedirectAttributes redirect) {
    try {
      return withFilters(
          decideNormalization(
              profileId, year, selected, excluded, normalizationReason, planId, authentication),
          filter);
    } catch (ResponseStatusException e) {
      if (e.getStatusCode() != HttpStatus.BAD_REQUEST) throw e;
      redirect.addFlashAttribute("bankReviewError", e.getReason());
      return withFilters(spendingRedirect(profileId, year, planId), filter);
    }
  }

  public String decideNormalization(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam List<String> selected,
      @RequestParam boolean excluded,
      @RequestParam(required = false) String normalizationReason,
      @RequestParam(required = false) Long planId,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    var years = ownedBookingYears(profileId);
    var ids = selectedInYear(selected, years, year);
    String reason = normalizationReason == null ? "" : normalizationReason.strip();
    if (excluded && reason.length() > 500) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use up to 500 characters");
    }
    var report = report(profileId, year, coverage(profileId, reviewYear(year)));
    var family = report.linkedBookings(Set.copyOf(ids));
    var closed = BankReviewEvidence.closedYears(profileId, jdbc);
    if (family.stream().map(years::get).anyMatch(closed::contains)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "This exclusion would affect a closed Planning year.");
    }
    var affected = excluded ? ids : List.copyOf(family);
    for (var id : affected) {
      if (excluded) {
        jdbc.update(
            """
            INSERT INTO investory.bank_review_normalization_exclusion
                (statement_id, source_ordinal, reason)
            VALUES (?, ?, ?)
            ON CONFLICT (statement_id, source_ordinal) DO UPDATE SET reason = excluded.reason
            """,
            id.statementId(),
            id.sourceOrdinal(),
            reason.isEmpty() ? null : reason);
      } else {
        jdbc.update(
            """
            DELETE FROM investory.bank_review_normalization_exclusion
            WHERE statement_id = ? AND source_ordinal = ?
            """,
            id.statementId(),
            id.sourceOrdinal());
      }
    }
    return spendingRedirect(profileId, year, planId);
  }

  @GetMapping(value = "/totals.csv", produces = "text/csv")
  @Transactional(readOnly = true)
  public ResponseEntity<String> export(
      @PathVariable long profileId, @PathVariable int year, Authentication authentication) {
    checkRead(profileId, authentication);
    var report = report(profileId, year, coverage(profileId, reviewYear(year)));
    return export(year, report.totals(), "annual-bank-review-" + year, "net_booked_cash");
  }

  @GetMapping(value = "/normalized.csv", produces = "text/csv")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ResponseEntity<String> exportNormalized(
      @PathVariable long profileId, @PathVariable int year, Authentication authentication) {
    checkRead(profileId, authentication);
    var period = reviewYear(year);
    var normalized =
        normalize(
            CurrencyType.PLN,
            report(profileId, year, coverage(profileId, period)),
            normalizationExclusions(profileId).keySet());
    if (normalized.totals() == null) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, normalized.unavailable());
    }
    return export(
        year,
        Map.of(normalized.currency().name(), normalized.totals()),
        "annual-bank-review-" + year + "-normalized",
        "net_reviewed_cash");
  }

  @GetMapping(value = "/monthly.csv", produces = "text/csv")
  @Transactional(readOnly = true)
  public ResponseEntity<String> exportMonthly(
      @PathVariable long profileId, @PathVariable int year, Authentication authentication) {
    checkRead(profileId, authentication);
    var period = reviewYear(year);
    var report = report(profileId, year, coverage(profileId, period));
    var csv =
        new StringBuilder(
            "month,currency,net_booked_cash,classified_income,spending_cash,refund_cash,estimated_allocation_cash,"
                + "tax_cash,owned_transfer_cash,exceptional_cash,investment_funding_cash,fx_exchange_cash,"
                + "unclassified_cash,unclassified_credits,unclassified_debits,unclassified_count,provisional,"
                + "rental_receipt_cash,rental_cost_cash,business_funding_cash,withdrawal_cash\r\n");
    for (var month : report.monthlyBreakdowns()) {
      var amount = month.flows();
      csv.append(month.month()).append(',').append(month.currency()).append(',');
      appendAmounts(
          csv,
          amount.cashChange(),
          amount.income(),
          amount.spendingCash(),
          amount.refunds(),
          amount.estimatedAllocationCash(),
          amount.taxCash(),
          amount.transfers(),
          amount.exceptional(),
          amount.investmentFunding(),
          amount.fxExchange(),
          amount.unclassifiedCash(),
          amount.unclassifiedCredits(),
          amount.unclassifiedDebits());
      csv.append(amount.unclassifiedCount()).append(",true,");
      appendFundingCash(
          csv,
          amount.rentalReceipts(),
          amount.rentalCostCash(),
          amount.businessFunding(),
          amount.withdrawalCash());
    }
    return csvResponse("annual-bank-monthly-" + year, csv);
  }

  private static ResponseEntity<String> export(
      int year,
      Map<String, AnnualBankCashFlows.Totals> totals,
      String filename,
      String cashColumn) {
    var csv =
        new StringBuilder(
            "year,currency,"
                + cashColumn
                + ",classified_income,net_classified_spending,estimated_spending,net_tax_paid,provisional,"
                + "owned_transfer_cash,exceptional_cash,investment_funding_cash,fx_exchange_cash,"
                + "unclassified_cash,unclassified_credits,unclassified_debits,unclassified_count,"
                + "rental_receipt_cash,rental_cost_cash,business_funding_cash,withdrawal_cash\r\n");
    new TreeMap<>(totals)
        .forEach(
            (currency, total) -> {
              csv.append(year)
                  .append(',')
                  .append(currency)
                  .append(',')
                  .append(total.cashChange().toPlainString())
                  .append(',')
                  .append(total.income().toPlainString())
                  .append(',')
                  .append(total.spending().toPlainString())
                  .append(',')
                  .append(total.estimatedSpending().toPlainString())
                  .append(',')
                  .append(total.tax().toPlainString())
                  .append(",true,");
              appendAmounts(
                  csv,
                  total.transfers(),
                  total.exceptional(),
                  total.investmentFunding(),
                  total.fxExchange(),
                  total.unclassifiedCash(),
                  total.unclassifiedCredits(),
                  total.unclassifiedDebits());
              csv.append(total.unclassifiedCount()).append(',');
              appendFundingCash(
                  csv,
                  total.rentalReceipts(),
                  total.rentalOperatingCosts().negate(),
                  total.businessFunding(),
                  total.cashWithdrawals().negate());
            });
    return csvResponse(filename, csv);
  }

  private static void appendAmounts(StringBuilder csv, BigDecimal... amounts) {
    for (BigDecimal amount : amounts) csv.append(amount.toPlainString()).append(',');
  }

  private static void appendFundingCash(
      StringBuilder csv,
      BigDecimal receipts,
      BigDecimal costs,
      BigDecimal businessFunding,
      BigDecimal withdrawals) {
    appendAmounts(csv, receipts, costs, businessFunding);
    csv.append(withdrawals.toPlainString()).append("\r\n");
  }

  private static ResponseEntity<String> csvResponse(String filename, StringBuilder csv) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .header("Content-Disposition", "attachment; filename=" + filename + ".csv")
        .body(csv.toString());
  }

  private PortfolioContext portfolio(long profileId) {
    return portfolios
        .findById(profileId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
  }

  static BigDecimal planningSpending(
      AnnualBankCashFlows.Report report,
      Map<EntryId, BankSpendingReview.Assignment> assignments,
      java.util.function.Function<AnnualBankCashFlows.Entry, BigDecimal> convert) {
    var spending = BigDecimal.ZERO;
    try {
      for (var booking : report.bookings()) {
        if (booking.kind().estimated()) continue;
        var amounts = report.spendingAmounts(booking);
        var household =
            amounts.keySet().stream()
                .filter(
                    id -> {
                      var assignment = assignments.get(id);
                      return assignment == null
                          || assignment.treatment() != BankSpendingReview.Treatment.OUTSIDE_BUDGET;
                    })
                .toList();
        if (household.isEmpty()) continue;
        var converted = BankReviewEvidence.convertPortions(booking.entry(), amounts, convert);
        for (var id : household) spending = spending.subtract(converted.get(id));
      }
      return spending;
    } catch (CurrencyConversionUnavailableException e) {
      return null;
    }
  }

  private static ReviewScope effectiveScope(ReviewFilter filter, int unresolved) {
    if (filter.booking() != null) return ReviewScope.ALL;
    boolean unclassifiedOnly =
        Boolean.TRUE.equals(filter.unresolved())
            || (filter.unresolved() == null
                && filter.kind() == null
                && filter.rentalAssetId() == null
                && filter.fundingPurpose() == null
                && filter.spendingBucket() == null
                && filter.linkedCategoryId() == null
                && filter.estimated() == null
                && filter.normalized() == null
                && unresolved > 0);
    return filter.scope() != null
            && (filter.scope() != ReviewScope.NEEDS_CLASSIFICATION
                || (filter.rentalAssetId() == null && filter.fundingPurpose() == null))
        ? filter.scope()
        : unclassifiedOnly ? ReviewScope.NEEDS_CLASSIFICATION : ReviewScope.ALL;
  }

  private static List<ReviewRow> matchingRows(
      int year,
      List<LedgerTransaction> rows,
      AnnualBankCashFlows.Report report,
      Map<EntryId, Decision> decisions,
      Map<EntryId, BankSpendingReview.Assignment> assignments,
      Map<EntryId, NormalizationExclusion> effectiveExclusions,
      ReviewFilter filter) {
    var classifications = BankSpendingReview.bookingKinds(report);
    var singleOriginals = report.adjustmentOriginals();
    return rows.stream()
        .filter(row -> row.transaction().bookingDate().getYear() == year)
        .map(
            row -> {
              var id = new EntryId(row.statementId(), row.sourceOrdinal());
              var transaction = row.transaction();
              return new ReviewRow(
                  rowKey(id),
                  row.accountId(),
                  transaction.bookingDate(),
                  transaction.remittanceInformation(),
                  row.title(),
                  transaction.counterpartyName(),
                  transaction.counterpartyAccount(),
                  row.rawCounterpartyAccount(),
                  transaction.amount().toPlainString(),
                  transaction.currency(),
                  classifications.get(id),
                  assignments.get(singleOriginals.getOrDefault(id, id)),
                  effectiveExclusions.get(id));
            })
        .filter(filter::matchesDetails)
        .filter(
            row -> {
              var id = parseId(row.key());
              var allocations = report.adjustmentAllocations().get(id);
              if (row.kind() == Kind.RENTAL_REFUND && allocations != null) {
                id = allocations.keySet().iterator().next();
              }
              return filter.matchesContext(decisions.get(id));
            })
        .toList();
  }

  private static List<ReviewRow> scopedRows(
      List<ReviewRow> matched,
      ReviewScope scope,
      ReviewFilter filter,
      AnnualBankCashFlows.Report report,
      Map<EntryId, BankSpendingReview.Assignment> assignments) {
    return matched.stream()
        .filter(row -> matchesScope(scope, filter, row, report, assignments))
        .filter(
            row -> scope == ReviewScope.NEEDS_CLASSIFICATION || filter.matchesClassification(row))
        .toList();
  }

  private static List<BankSpendingReview.ActiveRuleGroup> activeRuleGroups(
      long profileId,
      int year,
      List<LedgerTransaction> rows,
      List<ReviewRow> filtered,
      ReviewScope scope,
      ReviewFilter filter,
      AnnualBankCashFlows.Report report,
      Map<EntryId, Decision> decisions,
      Map<EntryId, BankSpendingReview.Assignment> assignments,
      List<BankSpendingReview.Rule> rules,
      Set<String> ownedAccounts,
      Set<EntryId> excluded) {
    var keys = filtered.stream().map(ReviewRow::key).collect(Collectors.toSet());
    return BankSpendingReview.reviewActive(
        profileId,
        rows.stream()
            .filter(
                row -> keys.contains(rowKey(new EntryId(row.statementId(), row.sourceOrdinal()))))
            .toList(),
        report,
        decisions,
        assignments,
        rules,
        ownedAccounts,
        excluded,
        year + ":" + scope.name() + ":" + withFilters("redirect:/", filter));
  }

  private static boolean matchesScope(
      ReviewScope scope,
      ReviewFilter filter,
      ReviewRow row,
      AnnualBankCashFlows.Report report,
      Map<EntryId, BankSpendingReview.Assignment> assignments) {
    return anyAssignment(
        row,
        report,
        assignments,
        assignment -> matchesSelection(scope, filter, row.kind(), assignment));
  }

  private static boolean matchesSelection(
      ReviewScope scope, ReviewFilter filter, Kind kind, BankSpendingReview.Assignment assignment) {
    return scope.includes(kind, assignment) && filter.matchesSpending(kind, assignment);
  }

  private Map<String, String> selectedRefundCredits(
      List<ReviewRow> pageRows,
      ReviewScope scope,
      ReviewFilter filter,
      AnnualBankCashFlows.Report report,
      Map<EntryId, BankSpendingReview.Assignment> assignments,
      CurrencyType currency) {
    var splitIds =
        pageRows.stream()
            .filter(row -> isSpending(row.kind()))
            .map(row -> parseId(row.key()))
            .filter(id -> report.adjustmentAllocations().getOrDefault(id, Map.of()).size() > 1)
            .collect(Collectors.toSet());
    if (splitIds.isEmpty()) return Map.of();
    var credits = new HashMap<String, String>();
    for (var booking : report.bookings()) {
      var id = booking.entry().id();
      if (!splitIds.contains(id)) continue;
      try {
        var amounts =
            BankReviewEvidence.convertPortions(
                booking.entry(), report.spendingAmounts(booking), part -> convert(part, currency));
        var credit =
            amounts.entrySet().stream()
                .filter(
                    part ->
                        matchesSelection(
                            scope, filter, booking.kind(), assignments.get(part.getKey())))
                .map(Map.Entry::getValue)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        credits.put(rowKey(id), credit.stripTrailingZeros().toPlainString() + " " + currency);
      } catch (CurrencyConversionUnavailableException e) {
        credits.put(rowKey(id), "unavailable (" + e.getMessage() + ")");
      }
    }
    return credits;
  }

  private static boolean anyAssignment(
      ReviewRow row,
      AnnualBankCashFlows.Report report,
      Map<EntryId, BankSpendingReview.Assignment> assignments,
      java.util.function.Predicate<BankSpendingReview.Assignment> condition) {
    var split = report.adjustmentAllocations().get(parseId(row.key()));
    return split == null
        ? condition.test(row.assignment())
        : split.keySet().stream().map(assignments::get).anyMatch(condition);
  }

  private static boolean hasEstimatedConsumption(AnnualBankCashFlows.Report report) {
    return report.bookings().stream().anyMatch(booking -> booking.kind().estimated());
  }

  private NormalizedReview normalize(
      CurrencyType currency, AnnualBankCashFlows.Report report, Set<EntryId> excluded) {
    if (report.bookings().isEmpty())
      return new NormalizedReview(currency, null, "No booked transactions");
    try {
      return new NormalizedReview(
          currency, report.normalizedTotals(entry -> convert(entry, currency), excluded), null);
    } catch (CurrencyConversionUnavailableException e) {
      return new NormalizedReview(currency, null, e.getMessage());
    }
  }

  private BigDecimal convert(Entry entry, CurrencyType target) {
    return BankReviewEvidence.convert(entry, target, fx);
  }

  private RecurringReview normalizedRecurring(
      AnnualBankCashFlows.Report report,
      Set<EntryId> excluded,
      Map<EntryId, BankSpendingReview.Assignment> assignments) {
    BigDecimal recurring = BigDecimal.ZERO;
    int included = 0;
    int missing = 0;
    try {
      for (var booking : report.bookings()) {
        var entry = booking.entry();
        if (excluded.contains(entry.id())) continue;
        if (booking.kind().estimated()) continue;
        var amounts = report.spendingAmounts(booking);
        Map<EntryId, BigDecimal> converted = null;
        for (var original : amounts.keySet()) {
          var assignment = assignments.get(original);
          if (assignment == null || !assignment.complete()) {
            missing++;
          } else if (assignment.treatment() == BankSpendingReview.Treatment.RECURRING) {
            if (converted == null) {
              converted =
                  BankReviewEvidence.convertPortions(
                      entry, amounts, portion -> convert(portion, CurrencyType.PLN));
            }
            recurring = recurring.subtract(converted.get(original));
            included++;
          }
        }
      }
    } catch (CurrencyConversionUnavailableException e) {
      return new RecurringReview(null, missing, e.getMessage());
    }
    return new RecurringReview(included == 0 ? null : recurring, missing, null);
  }

  private Map<EntryId, Integer> ownedBookingYears(long profileId) {
    return bookingYears(rows(profileId));
  }

  private static Map<EntryId, Integer> bookingYears(
      List<BankStatementLedger.LedgerTransaction> rows) {
    return rows.stream()
        .collect(
            Collectors.toMap(
                row -> new EntryId(row.statementId(), row.sourceOrdinal()),
                row -> row.transaction().bookingDate().getYear()));
  }

  private static void checkLinkedOriginals(List<EntryId> ids, Map<EntryId, Decision> decisions) {
    if (decisions.values().stream().flatMap(Decision::originals).anyMatch(ids::contains)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Reset linked adjustment decisions before changing their original spending bookings.");
    }
  }

  private static List<EntryId> selectedInYear(
      List<String> selected, Map<EntryId, Integer> owned, int year) {
    var ids = selected.stream().map(AnnualBankReviewController::parseId).distinct().toList();
    if (ids.isEmpty()
        || ids.stream().anyMatch(id -> !Integer.valueOf(year).equals(owned.get(id)))) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Select rows from this review year");
    }
    return ids;
  }

  private Map<EntryId, NormalizationExclusion> normalizationExclusions(long profileId) {
    var exclusions = new LinkedHashMap<EntryId, NormalizationExclusion>();
    BankReviewEvidence.normalizationExclusionReasons(profileId, jdbc)
        .forEach((id, reason) -> exclusions.put(id, new NormalizationExclusion(id, reason)));
    return exclusions;
  }

  private static Map<EntryId, NormalizationExclusion> effectiveExclusions(
      AnnualBankCashFlows.Report report, Map<EntryId, NormalizationExclusion> manual) {
    var result = new LinkedHashMap<EntryId, NormalizationExclusion>();
    var effective = report.effectiveExclusions(manual.keySet());
    var sources =
        manual.values().stream()
            .sorted(
                java.util.Comparator.comparingLong(
                        (NormalizationExclusion value) -> value.id().statementId())
                    .thenComparingInt(value -> value.id().sourceOrdinal()))
            .toList();
    report.bookings().stream()
        .map(row -> row.entry().id())
        .filter(effective::contains)
        .forEach(
            id -> {
              var selection = manual.get(id);
              var family = report.linkedBookings(Set.of(id));
              var linked =
                  sources.stream()
                      .filter(value -> !id.equals(value.id()) && family.contains(value.id()))
                      .map(value -> new ExclusionSource(value.id(), value.reason()))
                      .toList();
              result.put(
                  id,
                  new NormalizationExclusion(
                      id,
                      selection == null
                          ? "Linked purchase or adjustment excluded"
                          : selection.reason(),
                      linked));
            });
    return result;
  }

  private List<BankStatementLedger.LedgerTransaction> rows(long profileId) {
    return ledger.transactions(profileId, LocalDate.of(1, 1, 1), LocalDate.of(9999, 12, 31));
  }

  private Map<Long, Integer> coverage(long profileId, Year year) {
    return ledger.statementCoverage(profileId, year.atDay(1), year.atDay(year.length()));
  }

  private static Year reviewYear(int year) {
    if (year < 1 || year > 9999) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid review year");
    }
    return Year.of(year);
  }

  private Map<EntryId, Decision> decisions(long profileId) {
    return BankReviewEvidence.decisions(profileId, jdbc);
  }

  private AnnualBankCashFlows.Report report(long profileId, int year, Map<Long, Integer> coverage) {
    return report(
        year, rows(profileId), decisions(profileId), ledger.accounts(profileId), coverage);
  }

  private static AnnualBankCashFlows.Report report(
      int year,
      List<BankStatementLedger.LedgerTransaction> rows,
      Map<EntryId, Decision> decisions,
      List<BankStatementLedger.Account> accounts,
      Map<Long, Integer> coverage) {
    return BankReviewEvidence.report(year, rows, decisions, accounts, coverage);
  }

  private static EntryId parseId(String value) {
    var parts = value.strip().split(":", -1);
    if (parts.length == 2) {
      try {
        return new EntryId(Long.parseLong(parts[0]), Integer.parseInt(parts[1]));
      } catch (NumberFormatException ignored) {
        // Use the same non-sensitive error for every malformed row key.
      }
    }
    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid bank row reference");
  }

  private void checkRead(long profileId, Authentication authentication) {
    if (!authorization.canReadScoped(profileId, authentication)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
  }

  private void checkWrite(long profileId, Authentication authentication) {
    if (!authorization.canWriteScoped(profileId, authentication)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
  }

  private static String redirect(long profileId, int year) {
    return "redirect:/portfolios/" + profileId + "/annual-bank-review/" + year;
  }

  private static String spendingRedirect(long profileId, int year, Long planId) {
    return redirect(profileId, year) + (planId == null ? "" : "?planId=" + planId);
  }

  private static String rowKey(EntryId id) {
    return id.statementId() + ":" + id.sourceOrdinal();
  }

  private static String withFilters(String target, ReviewFilter filter) {
    var url = UriComponentsBuilder.fromUriString(target.substring("redirect:".length()));
    var params = filterParams(filter);
    params.keySet().forEach(key -> url.queryParam(key, "{" + key + "}"));
    return "redirect:"
        + url.fragment("bank-transaction-review").encode().buildAndExpand(params).toUriString();
  }

  private static Map<String, Object> filterParams(ReviewFilter filter) {
    var params = new LinkedHashMap<String, Object>();
    if (filter.from() != null) params.put("from", filter.from());
    if (filter.through() != null) params.put("through", filter.through());
    if (filter.accountId() != null) params.put("accountId", filter.accountId());
    if (filter.kind() != null) params.put("kind", filter.kind());
    if (filter.counterparty() != null && !filter.counterparty().isBlank()) {
      params.put("counterparty", filter.counterparty());
    }
    if (filter.description() != null && !filter.description().isBlank()) {
      params.put("description", filter.description());
    }
    if (filter.unresolved() != null) params.put("unresolved", filter.unresolved());
    if (filter.scope() != null) params.put("scope", filter.scope());
    if (filter.linkedCategoryId() != null)
      params.put("linkedCategoryId", filter.linkedCategoryId());
    if (filter.spendingBucket() != null) params.put("spendingBucket", filter.spendingBucket());
    if (filter.selectedScenario() != null)
      params.put("selectedScenario", filter.selectedScenario());
    if (filter.rentalAssetId() != null) params.put("rentalAssetId", filter.rentalAssetId());
    if (filter.fundingPurpose() != null) params.put("fundingPurpose", filter.fundingPurpose());
    if (filter.estimated() != null) params.put("estimated", filter.estimated());
    if (filter.normalized() != null) params.put("normalized", filter.normalized());
    if (filter.booking() != null) params.put("booking", filter.booking());
    return params;
  }

  private static List<FlowRow> flowRows(AnnualBankCashFlows.Report report) {
    var rows = new ArrayList<FlowRow>();
    report
        .annualBreakdowns()
        .forEach((currency, totals) -> rows.add(new FlowRow("Annual", currency, totals)));
    report
        .averageMonthlyBreakdowns()
        .forEach((currency, totals) -> rows.add(new FlowRow("Annual / 12", currency, totals)));
    report
        .monthlyBreakdowns()
        .forEach(
            month ->
                rows.add(new FlowRow(month.month().toString(), month.currency(), month.flows())));
    return List.copyOf(rows);
  }

  public record FlowRow(String period, String currency, Breakdown flows) {}

  private static Map<String, List<OriginalBookingLink>> adjustmentLinks(
      long profileId, List<LedgerTransaction> rows, AnnualBankCashFlows.Report report) {
    if (report.adjustmentAllocations().isEmpty()) return Map.of();
    var dates =
        rows.stream()
            .collect(
                Collectors.toMap(
                    row -> new EntryId(row.statementId(), row.sourceOrdinal()),
                    row -> row.transaction().bookingDate()));
    return report.adjustmentAllocations().entrySet().stream()
        .collect(
            Collectors.toMap(
                entry -> rowKey(entry.getKey()),
                entry ->
                    entry.getValue().keySet().stream()
                        .filter(dates::containsKey)
                        .sorted(
                            Comparator.comparing((EntryId id) -> dates.get(id))
                                .thenComparing(AnnualBankReviewController::rowKey))
                        .map(
                            id -> {
                              var date = dates.get(id);
                              var key = rowKey(id);
                              var url =
                                  UriComponentsBuilder.fromPath(
                                          "/portfolios/{profileId}/annual-bank-review/{year}")
                                      .queryParam("booking", "{booking}")
                                      .fragment("bank-transaction-review")
                                      .encode()
                                      .buildAndExpand(profileId, date.getYear(), key)
                                      .toUriString();
                              return new OriginalBookingLink(url, date + " (" + key + ")");
                            })
                        .toList()));
  }

  private static List<ReviewGroup> reviewGroups(
      List<ReviewRow> rows,
      AnnualBankCashFlows.Report report,
      Map<EntryId, Decision> decisions,
      Map<EntryId, BankSpendingReview.Assignment> assignments,
      Map<String, List<OriginalBookingLink>> adjustmentLinks) {
    var groups =
        rows.stream()
            .filter(row -> row.exclusion() == null)
            .filter(
                row ->
                    row.kind() == Kind.REVIEW
                        || matchesScope(
                            ReviewScope.NEEDS_ASSIGNMENT,
                            new ReviewFilter(null, null, null, null, null, null, null),
                            row,
                            report,
                            assignments))
            .collect(
                Collectors.groupingBy(
                    row -> {
                      var id = parseId(row.key());
                      var decision = decisions.get(id);
                      return new ReviewGroupKey(
                          row.accountId(),
                          row.kind(),
                          row.description(),
                          row.title(),
                          row.counterpartyName(),
                          row.counterpartyAccount(),
                          row.currency(),
                          new BigDecimal(row.amount()).signum(),
                          report.adjustmentAllocations().containsKey(id),
                          row.kind() == Kind.REVIEW
                                  && decision != null
                                  && decision.kind() != Kind.REVIEW
                              ? decision.kind()
                              : null);
                    },
                    LinkedHashMap::new,
                    Collectors.toList()));
    return groups.entrySet().stream()
        .map(
            entry -> {
              var amounts =
                  entry.getValue().stream().map(row -> new BigDecimal(row.amount())).toList();
              var key = entry.getKey();
              return new ReviewGroup(
                  key.accountId(),
                  key.operation(),
                  key.title(),
                  key.counterparty(),
                  key.currency(),
                  key.blockedDecision() != null
                      ? "Confirmed decision blocked: " + key.blockedDecision().name()
                      : key.kind() == Kind.REVIEW
                          ? "Unknown economic purpose"
                          : "Missing household category or treatment",
                  key.blockedDecision() != null
                      ? "Review the decision's source evidence"
                      : key.kind() == Kind.REVIEW
                          ? "Confirm economic purpose"
                          : key.inherited()
                              ? "Review the original spending assignment"
                              : "Assign a household category or treatment",
                  amounts.stream().map(BigDecimal::abs).reduce(BigDecimal.ZERO, BigDecimal::add),
                  amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add),
                  entry.getValue().size(),
                  key.inherited()
                      ? List.of()
                      : entry.getValue().stream().map(ReviewRow::key).toList(),
                  key.inherited(),
                  entry.getValue().stream()
                      .flatMap(row -> adjustmentLinks.getOrDefault(row.key(), List.of()).stream())
                      .distinct()
                      .toList());
            })
        .toList();
  }

  private record ReviewGroupKey(
      long accountId,
      Kind kind,
      String operation,
      String title,
      String counterparty,
      String counterpartyAccount,
      String currency,
      int direction,
      boolean inherited,
      Kind blockedDecision) {}

  public record ReviewGroup(
      long accountId,
      String operation,
      String title,
      String counterparty,
      String currency,
      String status,
      String proposedAction,
      BigDecimal gross,
      BigDecimal net,
      int count,
      List<String> keys,
      boolean inherited,
      List<OriginalBookingLink> originals) {}

  public record OriginalBookingLink(String url, String label) {}

  public record AdjustmentOriginal(String key, String label) {}

  public record ImportFeedback(
      BankStatementLedger.ImportResult statement,
      long autoLinked,
      long automaticTransfers,
      long needsClassification,
      long needsAssignment,
      int ruleConflicts,
      long closedYearBookings) {}

  public enum ReviewScope {
    ALL("All"),
    NEEDS_CLASSIFICATION("Needs classification"),
    NEEDS_ASSIGNMENT("Needs category/treatment"),
    REVIEWED("Reviewed");

    private final String label;

    ReviewScope(String label) {
      this.label = label;
    }

    public String label() {
      return label;
    }

    boolean includes(Kind kind, BankSpendingReview.Assignment assignment) {
      boolean needsAssignment = isSpending(kind) && (assignment == null || !assignment.complete());
      return switch (this) {
        case ALL -> true;
        case NEEDS_CLASSIFICATION -> kind == Kind.REVIEW;
        case NEEDS_ASSIGNMENT -> needsAssignment;
        case REVIEWED -> kind != Kind.REVIEW && !needsAssignment;
      };
    }
  }

  public enum SpendingBucket {
    ALL_SPENDING,
    RECURRING,
    ANNUAL_EXTRA,
    ANNUAL_EXTRA_UNCATEGORIZED,
    OUTSIDE_BUDGET,
    UNASSIGNED
  }

  private static boolean isSpending(Kind kind) {
    return switch (kind) {
      case SPENDING,
          REFUND,
          REIMBURSEMENT,
          REVERSAL,
          CATEGORY_REIMBURSEMENT,
          ESTIMATED_ALLOCATION,
          ESTIMATED_WITHDRAWAL ->
          true;
      default -> false;
    };
  }

  public record ExternalRentalCashRow(
      long holdingId,
      LocalDate month,
      String purpose,
      BigDecimal amount,
      CurrencyType currency,
      String evidence,
      String status) {}

  public record ReviewRow(
      String key,
      long accountId,
      LocalDate bookingDate,
      String description,
      String title,
      String counterpartyName,
      String counterpartyAccount,
      String rawCounterpartyAccount,
      String amount,
      String currency,
      Kind kind,
      BankSpendingReview.Assignment assignment,
      NormalizationExclusion exclusion) {
    public boolean spending() {
      return isSpending(kind);
    }

    public String classification() {
      return switch (kind) {
        case REVIEW -> "Needs review";
        case OWNED_TRANSFER -> "Owned transfer";
        case COVERED_CARD_TOP_UP -> "Card top-up (destination covered)";
        case COMPENSATION -> "Compensating transfer";
        case ESTIMATED_ALLOCATION -> "Estimated allocation";
        case RENTAL_RECEIPT -> "Rental receipt";
        case RENTAL_COST -> "Rental operating cost";
        case RENTAL_REFUND -> "Rental operating cost refund";
        case RENTAL_REIMBURSEMENT -> "Rental operating cost reimbursement";
        case MIXED_RENTAL_RECEIPT -> "Rent and rental operating cost reimbursement";
        case CATEGORY_REIMBURSEMENT -> "Household category reimbursement";
        case BUSINESS_FUNDING -> "Business funding proxy";
        case CASH_WITHDRAWAL -> "Cash withdrawal";
        case ESTIMATED_WITHDRAWAL -> "Cash withdrawal (estimated household spending)";
        default -> kind.name();
      };
    }
  }

  public record ReviewFilter(
      @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate through,
      Long accountId,
      Kind kind,
      String counterparty,
      String description,
      Boolean unresolved,
      ReviewScope scope,
      Long linkedCategoryId,
      SpendingBucket spendingBucket,
      SimulationScenario selectedScenario,
      Long rentalAssetId,
      FundingPurpose fundingPurpose,
      Boolean estimated,
      Boolean normalized,
      String booking) {
    public ReviewFilter(
        LocalDate from,
        LocalDate through,
        Long accountId,
        Kind kind,
        String counterparty,
        String description,
        Boolean unresolved) {
      this(
          from,
          through,
          accountId,
          kind,
          counterparty,
          description,
          unresolved,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null);
    }

    void validate() {
      if (booking != null) parseId(booking);
      if (from != null && through != null && from.isAfter(through)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid booking date range");
      }
    }

    boolean matchesContext(Decision decision) {
      return (rentalAssetId == null
              || decision != null
                  && (rentalAssetId.equals(decision.rentalAssetId())
                      || decision.rentalSplit() != null
                          && rentalAssetId.equals(decision.rentalSplit().reimbursementAssetId())))
          && (fundingPurpose == null
              || decision != null && fundingPurpose == decision.fundingPurpose());
    }

    boolean matchesClassification(ReviewRow row) {
      Kind effectiveKind = scope == null && Boolean.TRUE.equals(unresolved) ? Kind.REVIEW : kind;
      return (effectiveKind == null || row.kind() == effectiveKind)
          && (estimated == null || row.kind().estimated() == estimated);
    }

    boolean matchesSpending(Kind kind, BankSpendingReview.Assignment assignment) {
      if (linkedCategoryId != null
          && (assignment == null || !linkedCategoryId.equals(assignment.categoryId()))) {
        return false;
      }
      if (spendingBucket == null) return true;
      if (!isSpending(kind)) return false;
      boolean assigned = assignment != null && assignment.complete();
      return switch (spendingBucket) {
        case ALL_SPENDING -> true;
        case UNASSIGNED -> !assigned;
        case RECURRING ->
            assigned && assignment.treatment() == BankSpendingReview.Treatment.RECURRING;
        case ANNUAL_EXTRA ->
            assigned && assignment.treatment() == BankSpendingReview.Treatment.ANNUAL_EXTRA;
        case ANNUAL_EXTRA_UNCATEGORIZED ->
            assigned
                && assignment.treatment() == BankSpendingReview.Treatment.ANNUAL_EXTRA
                && assignment.categoryId() == null;
        case OUTSIDE_BUDGET ->
            assigned && assignment.treatment() == BankSpendingReview.Treatment.OUTSIDE_BUDGET;
      };
    }

    boolean matchesDetails(ReviewRow row) {
      return (booking == null || booking.equals(row.key()))
          && (from == null || !row.bookingDate().isBefore(from))
          && (through == null || !row.bookingDate().isAfter(through))
          && (!Boolean.TRUE.equals(normalized) || row.exclusion() == null)
          && (accountId == null || row.accountId() == accountId)
          && (contains(row.description(), description) || contains(row.title(), description))
          && (contains(row.counterpartyName(), counterparty)
              || contains(row.counterpartyAccount(), counterparty)
              || contains(row.rawCounterpartyAccount(), counterparty));
    }

    private static boolean contains(String value, String filter) {
      return filter == null
          || filter.isBlank()
          || value != null
              && value.toLowerCase(Locale.ROOT).contains(filter.strip().toLowerCase(Locale.ROOT));
    }
  }

  public record NormalizedReview(
      CurrencyType currency, AnnualBankCashFlows.Totals totals, String unavailable) {}

  public record RecurringReview(BigDecimal amount, int missing, String unavailable) {
    public boolean approvable() {
      return amount != null && amount.signum() >= 0 && missing == 0 && unavailable == null;
    }
  }
}
