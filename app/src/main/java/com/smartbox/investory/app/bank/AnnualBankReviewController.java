package com.smartbox.investory.app.bank;

import com.smartbox.investory.app.bank.IncompleteBankReviewApprovals.Evidence;
import com.smartbox.investory.config.AuthorizationService;
import com.smartbox.investory.integrations.bank.BankStatementLedger;
import com.smartbox.investory.profile.application.AnnualBankCashFlows;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Decision;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Entry;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.EntryId;
import com.smartbox.investory.profile.application.AnnualBankCashFlows.Kind;
import com.smartbox.investory.shared.currency.CurrencyConversion;
import com.smartbox.investory.shared.currency.CurrencyConversionUnavailableException;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.shared.portfolio.PortfolioContext;
import com.smartbox.investory.shared.portfolio.PortfolioContextReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Year;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Controller
@RequestMapping("/portfolios/{profileId}/annual-bank-review/{year}")
public class AnnualBankReviewController {
  private final BankStatementLedger ledger;
  private final JdbcTemplate jdbc;
  private final AuthorizationService authorization;
  private final PortfolioContextReader portfolios;
  private final CurrencyConversion fx;
  private final BankReviewPlanningBridge planning;
  private final IncompleteBankReviewApprovals approvals;

  public AnnualBankReviewController(
      BankStatementLedger ledger,
      JdbcTemplate jdbc,
      AuthorizationService authorization,
      PortfolioContextReader portfolios,
      CurrencyConversion fx,
      BankReviewPlanningBridge planning,
      IncompleteBankReviewApprovals approvals) {
    this.ledger = ledger;
    this.jdbc = jdbc;
    this.authorization = authorization;
    this.portfolios = portfolios;
    this.fx = fx;
    this.planning = planning;
    this.approvals = approvals;
  }

  @GetMapping
  @Transactional(readOnly = true)
  public String review(
      @PathVariable long profileId,
      @PathVariable int year,
      Authentication authentication,
      Model model) {
    checkRead(profileId, authentication);
    var period = reviewYear(year);
    var rows = rows(profileId);
    var accounts = ledger.accounts(profileId);
    var coverage = coverage(profileId, period);
    var report = report(year, rows, decisions(profileId), uncoveredAccounts(accounts, coverage));
    var unresolved = report.needsReview().size();
    var portfolio = portfolio(profileId);
    var normalized = normalize(portfolio.baseCurrency(), report);
    boolean canWrite = authorization.canWriteScoped(profileId, authentication);
    model.addAttribute("profileId", profileId);
    model.addAttribute("year", year);
    model.addAttribute("accounts", accounts);
    model.addAttribute("coveredDaysByAccount", coverage);
    model.addAttribute("daysInReviewYear", period.length());
    model.addAttribute("totals", new TreeMap<>(report.totals()));
    model.addAttribute("normalized", normalized);
    model.addAttribute("incompleteApprovals", approvals.history(profileId, year, authentication));
    boolean hasIncompleteCoverage = canWrite && approvals.hasIncompleteCoverage(year, coverage);
    boolean openDraft = hasIncompleteCoverage && approvals.hasDraft(profileId, year);
    model.addAttribute("canApproveIncomplete", openDraft);
    model.addAttribute("incompleteApprovalNeedsDraft", hasIncompleteCoverage && !openDraft);
    if (canWrite) {
      var planningTotals =
          portfolio.localCurrency() == portfolio.baseCurrency()
              ? normalized
              : normalize(portfolio.localCurrency(), report);
      var spending = spending(planningTotals);
      var planningBlocker = planning.blocker(year, coverage, unresolved, spending);
      model.addAttribute("planningBlocker", planningBlocker);
      if (planningBlocker == null && spending != null) {
        model.addAttribute("planningSpending", BankReviewPlanningBridge.displayAmount(spending));
        model.addAttribute("planningCurrency", portfolio.localCurrency());
      }
    }
    model.addAttribute("unresolvedCount", unresolved);
    model.addAttribute("bankCanWrite", canWrite);
    var classifications =
        report.bookings().stream()
            .collect(
                Collectors.toMap(
                    booking -> booking.entry().id(), AnnualBankCashFlows.ClassifiedBooking::kind));
    model.addAttribute(
        "bankRows",
        rows.stream()
            .filter(row -> row.transaction().bookingDate().getYear() == year)
            .map(
                row -> {
                  var id = new EntryId(row.statementId(), row.sourceOrdinal());
                  var transaction = row.transaction();
                  var kind = classifications.get(id);
                  return new ReviewRow(
                      id.statementId() + ":" + id.sourceOrdinal(),
                      transaction.bookingDate(),
                      transaction.remittanceInformation(),
                      transaction.amount().toPlainString(),
                      transaction.currency(),
                      switch (kind) {
                        case REVIEW -> "Needs review";
                        case OWNED_TRANSFER -> "Owned transfer";
                        case ESTIMATED_ALLOCATION -> "Estimated allocation";
                        default -> kind.name();
                      });
                })
            .toList());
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
    var period = reviewYear(year);
    var coverage = coverage(profileId, period);
    var report = report(profileId, year, coverage);
    var normalized = normalize(portfolio(profileId).baseCurrency(), report);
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
    approvals.approve(
        profileId,
        year,
        reason.strip(),
        authentication,
        new Evidence(
            coverage,
            report.needsReview().size(),
            report.totals(),
            normalized.currency().name(),
            normalized.totals(),
            normalized.unavailable(),
            classifications,
            statementIds,
            ledger.statementCoverageWindows(
                profileId, period.atDay(1), period.atDay(period.length()))));
    return redirect(profileId, year);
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
    var coverage = coverage(profileId, reviewYear(year));
    var report = report(profileId, year, coverage);
    var normalized = normalize(portfolio(profileId).localCurrency(), report);
    planning.stage(
        profileId,
        year,
        coverage,
        report.needsReview().size(),
        spending(normalized),
        core,
        discretionary);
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
  public String upload(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam long accountId,
      @RequestParam LocalDate from,
      @RequestParam LocalDate through,
      @RequestParam MultipartFile file,
      Authentication authentication)
      throws IOException {
    checkWrite(profileId, authentication);
    try {
      ledger.importStatement(profileId, accountId, from, through, file.getBytes());
    } catch (IllegalArgumentException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
    }
    return redirect(profileId, year);
  }

  @PostMapping("/decisions")
  @Transactional
  public String classify(
      @PathVariable long profileId,
      @PathVariable int year,
      @RequestParam List<String> selected,
      @RequestParam String classification,
      @RequestParam(required = false) String related,
      Authentication authentication) {
    checkWrite(profileId, authentication);
    Map<EntryId, Integer> owned =
        rows(profileId).stream()
            .collect(
                Collectors.toMap(
                    row -> new EntryId(row.statementId(), row.sourceOrdinal()),
                    row -> row.transaction().bookingDate().getYear()));
    EntryId original = related == null || related.isBlank() ? null : parseId(related);
    if (original != null && !owned.containsKey(original)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Related bank row is not available");
    }
    var ids = selected.stream().map(AnnualBankReviewController::parseId).distinct().toList();
    if (ids.isEmpty()
        || ids.stream().anyMatch(id -> !Integer.valueOf(year).equals(owned.get(id)))) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Select rows from this review year");
    }
    if (classification.equals("RESET")) {
      for (EntryId id : ids) {
        jdbc.update(
            "DELETE FROM investory.bank_review_decision WHERE statement_id = ? AND source_ordinal = ?",
            id.statementId(),
            id.sourceOrdinal());
      }
      return redirect(profileId, year);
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
    return redirect(profileId, year);
  }

  @GetMapping(value = "/totals.csv", produces = "text/csv")
  @Transactional(readOnly = true)
  public ResponseEntity<String> export(
      @PathVariable long profileId, @PathVariable int year, Authentication authentication) {
    checkRead(profileId, authentication);
    var report = report(profileId, year, coverage(profileId, reviewYear(year)));
    return export(year, report.totals(), "annual-bank-review-" + year);
  }

  @GetMapping(value = "/normalized.csv", produces = "text/csv")
  @Transactional(readOnly = true)
  public ResponseEntity<String> exportNormalized(
      @PathVariable long profileId, @PathVariable int year, Authentication authentication) {
    checkRead(profileId, authentication);
    var normalized =
        normalize(
            portfolio(profileId).baseCurrency(),
            report(profileId, year, coverage(profileId, reviewYear(year))));
    if (normalized.totals() == null) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, normalized.unavailable());
    }
    return export(
        year,
        Map.of(normalized.currency().name(), normalized.totals()),
        "annual-bank-review-" + year + "-normalized");
  }

  private static ResponseEntity<String> export(
      int year, Map<String, AnnualBankCashFlows.Totals> totals, String filename) {
    var csv =
        new StringBuilder(
            "year,currency,net_booked_cash,classified_income,net_classified_spending,estimated_spending,net_tax_paid,provisional\r\n");
    new TreeMap<>(totals)
        .forEach(
            (currency, total) ->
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
                    .append(",true\r\n"));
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

  private NormalizedReview normalize(CurrencyType currency, AnnualBankCashFlows.Report report) {
    if (report.bookings().isEmpty())
      return new NormalizedReview(currency, null, "No booked transactions");
    try {
      return new NormalizedReview(
          currency,
          report.normalizedTotals(
              entry -> {
                CurrencyType source;
                try {
                  source = CurrencyType.valueOf(entry.currency());
                } catch (IllegalArgumentException e) {
                  throw new CurrencyConversionUnavailableException(
                      "Unsupported bank currency: " + entry.currency());
                }
                return fx.convertToBaseCurrency(
                    entry.amount(), currency, source, entry.bookingDate());
              }),
          null);
    } catch (CurrencyConversionUnavailableException e) {
      return new NormalizedReview(currency, null, e.getMessage());
    }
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
        year,
        rows(profileId),
        decisions(profileId),
        uncoveredAccounts(ledger.accounts(profileId), coverage));
  }

  private static Set<String> uncoveredAccounts(
      List<BankStatementLedger.Account> accounts, Map<Long, Integer> coverage) {
    return accounts.stream()
        .filter(account -> Integer.valueOf(0).equals(coverage.get(account.id())))
        .map(BankStatementLedger.Account::externalAccountId)
        .collect(Collectors.toUnmodifiableSet());
  }

  private static AnnualBankCashFlows.Report report(
      int year,
      List<BankStatementLedger.LedgerTransaction> rows,
      Map<EntryId, Decision> decisions,
      Set<String> uncoveredAccounts) {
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
        uncoveredAccounts);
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

  public record ReviewRow(
      String key,
      LocalDate bookingDate,
      String description,
      String amount,
      String currency,
      String classification) {}

  public record NormalizedReview(
      CurrencyType currency, AnnualBankCashFlows.Totals totals, String unavailable) {}
}
