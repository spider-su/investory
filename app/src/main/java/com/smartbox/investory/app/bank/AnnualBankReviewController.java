package com.smartbox.investory.app.bank;

import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.BookingClassification;
import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.Evidence;
import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.ExclusionSource;
import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.NormalizationExclusion;
import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.SpendingAssignment;
import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.integrations.bank.BankStatementLedger.AccountRole;
import com.smartbox.investory.integrations.bank.MBankStatementParser;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Breakdown;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.retirement.api.RetirementPlanApi;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.shared.portfolio.PortfolioContext;
import com.smartbox.investory.shared.portfolio.PortfolioContextReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Year;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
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

  public AnnualBankReviewController(
      BankStatementLedger ledger,
      JdbcTemplate jdbc,
      AuthorizationService authorization,
      PortfolioContextReader portfolios,
      CurrencyConversion fx,
      BankReviewPlanningBridge planning,
      IncompleteBankReviewApprovals approvals,
      RetirementAnnualCostsApi annualCosts) {
    this.ledger = ledger;
    this.jdbc = jdbc;
    this.authorization = authorization;
    this.portfolios = portfolios;
    this.fx = fx;
    this.planning = planning;
    this.approvals = approvals;
    this.spendingReview = new BankSpendingReview(jdbc);
    this.annualCosts = annualCosts;
  }

  @GetMapping
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public String review(
      @PathVariable long profileId,
      @PathVariable int year,
      @ModelAttribute("filter") ReviewFilter filter,
      @RequestParam(required = false) Long planId,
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
    model.addAttribute(
        "bankCoverageWindows",
        ledger.statementCoverageWindows(profileId, period.atDay(1), period.atDay(period.length())));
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
    model.addAttribute("incompleteApprovals", approvals.history(profileId, year, authentication));
    boolean hasIncompleteCoverage =
        canWrite
            && approvals.hasIncompleteCoverage(
                year, expected, coverage.values().stream().anyMatch(days -> days > 0));
    boolean openDraft = hasIncompleteCoverage && approvals.hasDraft(profileId, year);
    model.addAttribute("canApproveIncomplete", openDraft);
    model.addAttribute("incompleteApprovalNeedsDraft", hasIncompleteCoverage && !openDraft);
    if (canWrite) {
      var planningTotals =
          portfolio.localCurrency() == CurrencyType.PLN && effectiveExclusions.isEmpty()
              ? normalized
              : normalize(portfolio.localCurrency(), report, Set.of());
      var spending = spending(planningTotals);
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
    boolean unclassifiedOnly =
        Boolean.TRUE.equals(filter.unresolved())
            || (filter.unresolved() == null && filter.kind() == null && unresolved > 0);
    model.addAttribute("unclassifiedOnly", unclassifiedOnly);
    model.addAttribute("bankCanWrite", canWrite);
    var categories = spendingReview.categories(profileId);
    var categoryNames =
        categories.stream()
            .collect(
                Collectors.toMap(
                    BankSpendingReview.Category::id, BankSpendingReview.Category::name));
    var assignments = spendingReview.assignments(profileId);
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
        "spendingAssignments",
        assignments.entrySet().stream()
            .collect(Collectors.toMap(entry -> rowKey(entry.getKey()), Map.Entry::getValue)));
    if (canWrite) model.addAttribute("spendingRules", spendingReview.activeRules(profileId));
    model.addAttribute("comparisonPlanId", planId);
    model.addAttribute("comparisonCurrency", portfolio.localCurrency());
    if (planId != null) {
      try {
        annualCosts
            .findSpendingBudget(profileId, planId, year)
            .ifPresent(
                budget -> {
                  var actuals =
                      BankSpendingReview.actuals(
                          report, decisions, assignments, portfolio.localCurrency().name());
                  model.addAttribute(
                      "spendingComparison",
                      BankSpendingReview.compare(budget, actuals, categoryNames));
                });
      } catch (RetirementPlanApi.PlanNotFoundException e) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Saved plan not found");
      }
      model.addAttribute(
          "comparisonCoverageComplete",
          !expected.isEmpty()
              && expected.values().stream().allMatch(days -> days == period.length()));
    }
    var classifications =
        report.bookings().stream()
            .collect(
                Collectors.toMap(
                    booking -> booking.entry().id(), AnnualBankCashFlows.ClassifiedBooking::kind));
    var matchingRows =
        rows.stream()
            .filter(row -> row.transaction().bookingDate().getYear() == year)
            .map(
                row -> {
                  var id = new EntryId(row.statementId(), row.sourceOrdinal());
                  var transaction = row.transaction();
                  var kind = classifications.get(id);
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
                      kind,
                      effectiveExclusions.get(id));
                })
            .filter(filter::matchesDetails)
            .toList();
    model.addAttribute("matchingBookingCount", matchingRows.size());
    model.addAttribute(
        "matchingUnclassifiedCount",
        matchingRows.stream().filter(row -> row.kind() == Kind.REVIEW).count());
    var filtered =
        matchingRows.stream()
            .filter(
                row ->
                    unclassifiedOnly
                        ? row.kind() == Kind.REVIEW
                        : filter.matchesClassification(row))
            .toList();
    int pageSize = 75;
    int pageCount = Math.max(1, (filtered.size() + pageSize - 1) / pageSize);
    int activePage = Math.clamp(page, 1, pageCount);
    int fromIndex = (activePage - 1) * pageSize;
    model.addAttribute("reviewPage", activePage);
    model.addAttribute("reviewPageCount", pageCount);
    model.addAttribute("filteredRowKeys", filtered.stream().map(ReviewRow::key).toList());
    model.addAttribute(
        "bankRows", filtered.subList(fromIndex, Math.min(fromIndex + pageSize, filtered.size())));
    model.addAttribute(
        "reviewGroups",
        filtered.stream()
            .filter(row -> row.kind() == Kind.REVIEW)
            .collect(
                Collectors.groupingBy(
                    row ->
                        new ReviewGroup(row.accountId(), row.description(), row.counterpartyName()),
                    LinkedHashMap::new,
                    Collectors.mapping(ReviewRow::key, Collectors.toList()))));
    if (canWrite) {
      var ownedAccounts =
          accounts.stream()
              .filter(AnnualBankReviewController::owned)
              .map(BankStatementLedger.Account::externalAccountId)
              .collect(Collectors.toUnmodifiableSet());
      model.addAttribute(
          "suggestions",
          BankReviewSuggestions.suggest(report, rows, decisions, ownedAccounts).entrySet().stream()
              .collect(Collectors.toMap(entry -> rowKey(entry.getKey()), Map.Entry::getValue)));
      model.addAttribute(
          "adjustmentOriginals",
          rows.stream()
              .filter(
                  row -> !row.transaction().bookingDate().isAfter(period.atDay(period.length())))
              .filter(
                  row -> {
                    var decision =
                        decisions.get(new EntryId(row.statementId(), row.sourceOrdinal()));
                    return decision != null
                        && decision.kind() == Kind.SPENDING
                        && row.transaction().amount().signum() < 0;
                  })
              .map(
                  row ->
                      new AdjustmentOriginal(
                          rowKey(new EntryId(row.statementId(), row.sourceOrdinal())),
                          row.transaction().bookingDate()
                              + " "
                              + row.transaction().amount().toPlainString()
                              + " "
                              + row.transaction().currency()
                              + " "
                              + (row.title() == null
                                  ? row.transaction().remittanceInformation()
                                  : row.title())))
              .toList());
    }
    return "annual-bank-review";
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
                        report.adjustmentOriginals().get(booking.entry().id())))
            .toList(),
        report.bookings().stream()
            .map(
                booking -> {
                  var id = booking.entry().id();
                  var assignment =
                      assignments.get(report.adjustmentOriginals().getOrDefault(id, id));
                  return assignment == null
                      ? null
                      : new SpendingAssignment(
                          id,
                          assignment.categoryId(),
                          assignment.categoryId() == null
                              ? null
                              : categoryNames.get(assignment.categoryId()),
                          assignment.treatment() == null ? null : assignment.treatment().name(),
                          assignment.ruleId());
                })
            .filter(java.util.Objects::nonNull)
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
    var normalized = normalize(portfolio(profileId).localCurrency(), report, Set.of());
    planning.stage(
        profileId,
        year,
        expectedCoverage(ledger.accounts(profileId), coverage),
        report.needsReview().size(),
        spending(normalized),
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

  @PostMapping("/statements")
  @Transactional
  public String upload(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam long accountId,
      @RequestParam MultipartFile file,
      Authentication authentication)
      throws IOException {
    checkWrite(profileId, authentication);
    try {
      var result = ledger.importWithStatus(profileId, accountId, file.getBytes());
      if (result.newlyImported()) {
        var ownedAccounts =
            ledger.accounts(profileId).stream()
                .filter(AnnualBankReviewController::owned)
                .map(BankStatementLedger.Account::externalAccountId)
                .map(MBankStatementParser::counterpartyAccount)
                .collect(Collectors.toUnmodifiableSet());
        spendingReview.applyRules(profileId, result.statementId(), ownedAccounts);
      }
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
    }
    return redirect(profileId, year);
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
    var report = report(profileId, year, coverage(profileId, reviewYear(year)));
    var spending =
        report.bookings().stream()
            .filter(row -> row.kind() == Kind.SPENDING)
            .map(row -> row.entry().id())
            .collect(Collectors.toUnmodifiableSet());
    var entries = selected.stream().map(AnnualBankReviewController::parseId).distinct().toList();
    if (entries.isEmpty() || !spending.containsAll(entries)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Select spending rows from this review year");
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
  public String createSpendingRule(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam long categoryId,
      @RequestParam(required = false) String account,
      @RequestParam(required = false) String title,
      @RequestParam(required = false) BankSpendingReview.Treatment treatment,
      @RequestParam(required = false) BigDecimal minimum,
      @RequestParam(required = false) Long planId,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    reviewYear(year);
    try {
      spendingReview.createRule(
          profileId,
          categoryId,
          account,
          title,
          treatment,
          minimum,
          portfolio(profileId).localCurrency().name());
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
    }
    return spendingRedirect(profileId, year, planId);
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

  public String classify(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam List<String> selected,
      @RequestParam String classification,
      @RequestParam(required = false) String related,
      @RequestParam(required = false) Long planId,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    var allRows = rows(profileId);
    var owned = bookingYears(allRows);
    EntryId original = related == null || related.isBlank() ? null : parseId(related);
    if (original != null && !owned.containsKey(original)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Related bank row is not available");
    }
    var ids = selectedInYear(selected, owned, year);
    var savedDecisions = decisions(profileId);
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
    boolean adjustment = kind == Kind.REFUND || kind == Kind.REIMBURSEMENT || kind == Kind.REVERSAL;
    if (kind == Kind.OWNED_TRANSFER
        || adjustment != (original != null)
        || (adjustment && ids.size() != 1)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Select one row and its original for an adjustment");
    }
    if (kind != Kind.SPENDING) checkLinkedOriginals(ids, savedDecisions);
    var projected = new HashMap<>(savedDecisions);
    ids.forEach(id -> projected.put(id, new Decision(kind, original)));
    var accounts = ledger.accounts(profileId);
    var coverage = coverage(profileId, reviewYear(year));
    var effective = report(year, allRows, projected, accounts, coverage);
    if (effective.bookings().stream()
        .filter(row -> ids.contains(row.entry().id()))
        .anyMatch(row -> row.kind() != kind)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          adjustment
              ? "Choose an earlier spending booking in the same currency and verify the remaining adjustment amount."
              : "The selected bookings do not qualify for that classification. Check their signs and account details.");
    }
    if (adjustment
        && report(year, allRows, savedDecisions, accounts, coverage)
            .adjustmentOriginals()
            .keySet()
            .stream()
            .anyMatch(
                id -> !ids.contains(id) && !effective.adjustmentOriginals().containsKey(id))) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "This would invalidate an existing adjustment. Review the other linked bookings first.");
    }
    for (EntryId id : ids) {
      jdbc.update(
          """
          INSERT INTO investory.bank_review_decision
              (statement_id, source_ordinal, kind, related_statement_id, related_source_ordinal)
          VALUES (?, ?, ?, ?, ?)
          ON CONFLICT (statement_id, source_ordinal) DO UPDATE SET kind = excluded.kind,
              related_statement_id = excluded.related_statement_id,
              related_source_ordinal = excluded.related_source_ordinal
          """,
          id.statementId(),
          id.sourceOrdinal(),
          kind.name(),
          original == null ? null : original.statementId(),
          original == null ? null : original.sourceOrdinal());
    }
    return spendingRedirect(profileId, year, planId);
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
    var ids = selectedInYear(selected, ownedBookingYears(profileId), year);
    String reason = normalizationReason == null ? "" : normalizationReason.strip();
    if (excluded && reason.length() > 500) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use up to 500 characters");
    }
    var affected = ids;
    if (!excluded) {
      var report = report(profileId, year, coverage(profileId, reviewYear(year)));
      var families =
          ids.stream()
              .map(id -> report.adjustmentOriginals().getOrDefault(id, id))
              .collect(Collectors.toSet());
      var expanded = new java.util.LinkedHashSet<>(families);
      report
          .adjustmentOriginals()
          .forEach(
              (adjustment, original) -> {
                if (families.contains(original)) expanded.add(adjustment);
              });
      affected = List.copyOf(expanded);
    }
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
                + "unclassified_cash,unclassified_credits,unclassified_debits,unclassified_count,provisional\r\n");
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
      csv.append(amount.unclassifiedCount()).append(",true\r\n");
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
                + "unclassified_cash,unclassified_credits,unclassified_debits,unclassified_count\r\n");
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
              csv.append(total.unclassifiedCount()).append("\r\n");
            });
    return csvResponse(filename, csv);
  }

  private static void appendAmounts(StringBuilder csv, BigDecimal... amounts) {
    for (BigDecimal amount : amounts) csv.append(amount.toPlainString()).append(',');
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

  private static BigDecimal spending(NormalizedReview normalized) {
    return normalized.totals() == null ? null : normalized.totals().spending();
  }

  private static boolean hasEstimatedConsumption(AnnualBankCashFlows.Report report) {
    return report.bookings().stream()
        .anyMatch(booking -> booking.kind() == Kind.ESTIMATED_ALLOCATION);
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
    CurrencyType source;
    try {
      source = CurrencyType.valueOf(entry.currency());
    } catch (IllegalArgumentException e) {
      throw new CurrencyConversionUnavailableException(
          "Unsupported bank currency: " + entry.currency());
    }
    return fx.convertToBaseCurrency(entry.amount(), target, source, entry.bookingDate());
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
        var original =
            switch (booking.kind()) {
              case SPENDING -> entry.id();
              case REFUND, REIMBURSEMENT, REVERSAL -> report.adjustmentOriginals().get(entry.id());
              default -> null;
            };
        if (original == null) continue;
        var assignment = assignments.get(original);
        if (assignment == null
            || assignment.categoryId() == null
            || assignment.treatment() == null) {
          missing++;
        } else if (assignment.treatment() == BankSpendingReview.Treatment.RECURRING) {
          recurring = recurring.subtract(convert(entry, CurrencyType.PLN));
          included++;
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
    if (decisions.values().stream()
        .anyMatch(decision -> decision.related() != null && ids.contains(decision.related()))) {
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
    return jdbc.query(
        """
        SELECT e.statement_id, e.source_ordinal, e.reason
        FROM investory.bank_review_normalization_exclusion e
        JOIN investory.bank_ledger_transaction t USING (statement_id, source_ordinal)
        JOIN investory.bank_ledger_statement s ON s.id = t.statement_id
        JOIN investory.bank_ledger_account a ON a.id = s.account_id
        WHERE a.profile_id = ?
        ORDER BY t.booking_date, e.statement_id, e.source_ordinal
        """,
        rs -> {
          var exclusions = new LinkedHashMap<EntryId, NormalizationExclusion>();
          while (rs.next()) {
            var id = new EntryId(rs.getLong("statement_id"), rs.getInt("source_ordinal"));
            exclusions.put(id, new NormalizationExclusion(id, rs.getString("reason")));
          }
          return exclusions;
        },
        profileId);
  }

  private static Map<EntryId, NormalizationExclusion> effectiveExclusions(
      AnnualBankCashFlows.Report report, Map<EntryId, NormalizationExclusion> manual) {
    var result = new LinkedHashMap<EntryId, NormalizationExclusion>();
    var effective = report.effectiveExclusions(manual.keySet());
    var originals = report.adjustmentOriginals();
    var sources =
        manual.values().stream()
            .sorted(
                java.util.Comparator.comparingLong(
                        (NormalizationExclusion value) -> value.id().statementId())
                    .thenComparingInt(value -> value.id().sourceOrdinal()))
            .collect(
                Collectors.groupingBy(value -> originals.getOrDefault(value.id(), value.id())));
    report.bookings().stream()
        .map(row -> row.entry().id())
        .filter(effective::contains)
        .forEach(
            id -> {
              var selection = manual.get(id);
              var linked =
                  sources.getOrDefault(originals.getOrDefault(id, id), List.of()).stream()
                      .filter(value -> !id.equals(value.id()))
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
    return jdbc.query(
        """
        SELECT d.* FROM investory.bank_review_decision d
        JOIN investory.bank_ledger_statement s ON s.id = d.statement_id
        JOIN investory.bank_ledger_account a ON a.id = s.account_id
        WHERE a.profile_id = ?
        """,
        rs -> {
          var decisions = new HashMap<EntryId, Decision>();
          while (rs.next()) {
            var target = rs.getObject("related_statement_id", Long.class);
            decisions.put(
                new EntryId(rs.getLong("statement_id"), rs.getInt("source_ordinal")),
                new Decision(
                    Kind.valueOf(rs.getString("kind")),
                    target == null
                        ? null
                        : new EntryId(target, rs.getInt("related_source_ordinal"))));
          }
          return decisions;
        },
        profileId);
  }

  private AnnualBankCashFlows.Report report(long profileId, int year, Map<Long, Integer> coverage) {
    return report(
        year, rows(profileId), decisions(profileId), ledger.accounts(profileId), coverage);
  }

  private static Set<String> uncoveredAccounts(
      List<BankStatementLedger.Account> accounts, Map<Long, Integer> coverage) {
    return accounts.stream()
        .filter(account -> owned(account) && Integer.valueOf(0).equals(coverage.get(account.id())))
        .map(BankStatementLedger.Account::externalAccountId)
        .collect(Collectors.toUnmodifiableSet());
  }

  private static boolean owned(BankStatementLedger.Account account) {
    return account.role() != AccountRole.EXTERNAL && account.role() != AccountRole.FAMILY;
  }

  private static Map<Long, Integer> expectedCoverage(
      List<BankStatementLedger.Account> accounts, Map<Long, Integer> coverage) {
    return accounts.stream()
        .filter(BankStatementLedger.Account::expectsStatements)
        .collect(
            Collectors.toMap(
                BankStatementLedger.Account::id,
                account -> coverage.getOrDefault(account.id(), 0)));
  }

  private static AnnualBankCashFlows.Report report(
      int year,
      List<BankStatementLedger.LedgerTransaction> rows,
      Map<EntryId, Decision> decisions,
      List<BankStatementLedger.Account> accounts,
      Map<Long, Integer> coverage) {
    return AnnualBankCashFlows.review(
        year,
        rows.stream()
            .map(
                row -> {
                  var transaction = row.transaction();
                  return new Entry(
                      new EntryId(row.statementId(), row.sourceOrdinal()),
                      transaction.externalAccountId(),
                      transaction.counterpartyAccount(),
                      transaction.bookingDate(),
                      transaction.currency(),
                      transaction.amount());
                })
            .toList(),
        decisions,
        uncoveredAccounts(accounts, coverage),
        accounts.stream()
            .filter(account -> !owned(account))
            .map(BankStatementLedger.Account::externalAccountId)
            .collect(Collectors.toUnmodifiableSet()),
        accounts.stream()
            .filter(account -> account.role() == AccountRole.INVESTMENT)
            .map(BankStatementLedger.Account::externalAccountId)
            .collect(Collectors.toUnmodifiableSet()));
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
    var queryText = new HashMap<String, String>();
    if (filter.from() != null) url.queryParam("from", filter.from());
    if (filter.through() != null) url.queryParam("through", filter.through());
    if (filter.accountId() != null) url.queryParam("accountId", filter.accountId());
    if (filter.kind() != null) url.queryParam("kind", filter.kind());
    if (filter.counterparty() != null && !filter.counterparty().isBlank()) {
      url.queryParam("counterparty", "{counterparty}");
      queryText.put("counterparty", filter.counterparty());
    }
    if (filter.description() != null && !filter.description().isBlank()) {
      url.queryParam("description", "{description}");
      queryText.put("description", filter.description());
    }
    if (filter.unresolved() != null) url.queryParam("unresolved", filter.unresolved());
    return "redirect:"
        + url.fragment("bank-transaction-review").encode().buildAndExpand(queryText).toUriString();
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

  public record ReviewGroup(long accountId, String operation, String counterparty) {}

  public record AdjustmentOriginal(String key, String label) {}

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
      NormalizationExclusion exclusion) {
    public String classification() {
      return switch (kind) {
        case REVIEW -> "Needs review";
        case OWNED_TRANSFER -> "Owned transfer";
        case ESTIMATED_ALLOCATION -> "Estimated allocation";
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
      Boolean unresolved) {
    void validate() {
      if (from != null && through != null && from.isAfter(through)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid booking date range");
      }
    }

    boolean matchesClassification(ReviewRow row) {
      Kind effectiveKind = Boolean.TRUE.equals(unresolved) ? Kind.REVIEW : kind;
      return effectiveKind == null || row.kind() == effectiveKind;
    }

    boolean matchesDetails(ReviewRow row) {
      return (from == null || !row.bookingDate().isBefore(from))
          && (through == null || !row.bookingDate().isAfter(through))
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
