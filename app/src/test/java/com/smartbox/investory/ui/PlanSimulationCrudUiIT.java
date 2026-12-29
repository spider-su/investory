package com.smartbox.investory.ui;

import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.Tracing;
import com.microsoft.playwright.assertions.PlaywrightAssertions;
import com.microsoft.playwright.options.AriaRole;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi;
import com.smartbox.investory.retirement.api.RetirementAnnualCostsApi.YearBudget;
import com.smartbox.investory.retirement.api.RetirementPlanApi;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule.Commitment;
import com.smartbox.investory.retirement.api.model.AnnualCostSchedule.Frequency;
import com.smartbox.investory.retirement.api.model.CreatePlanCommand;
import com.smartbox.investory.testsupport.FastDatabaseTest;
import com.smartbox.investory.testsupport.happyinvestor.HappyInvestorPlanFacts;
import com.smartbox.investory.testsupport.happyinvestor.HappyInvestorTestData;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.Year;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Plan Simulation Crud UI")
class PlanSimulationCrudUiIT extends FastDatabaseTest {

  private static final long PORTFOLIO_ID = HappyInvestorTestData.PORTFOLIO_ID;
  private static final long SOURCE_PLAN_ID = HappyInvestorPlanFacts.SEED_PLAN_ID;
  private static final Path ARTIFACT_DIRECTORY = Path.of("target", "ui-test-results");

  @Value("${local.server.port}")
  private int port;

  @Autowired private Clock applicationClock;

  @Autowired private JdbcTemplate jdbc;
  @Autowired private RetirementPlanApi plans;
  @Autowired private RetirementAnnualCostsApi costs;

  private Playwright playwright;
  private Browser browser;

  @BeforeAll
  void launchBrowser() {
    playwright = Playwright.create();
    browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
  }

  @AfterAll
  void closeBrowser() {
    if (browser != null) browser.close();
    if (playwright != null) playwright.close();
  }

  @Test
  void annualCostsTracksBookAndCommitmentSeparatelyOnDesktopAndMobile() throws IOException {
    Files.createDirectories(ARTIFACT_DIRECTORY);
    int year = 2024;
    var source = plans.details(PORTFOLIO_ID, SOURCE_PLAN_ID);
    long plan =
        plans.createPlan(
            new CreatePlanCommand(
                PORTFOLIO_ID,
                "Synthetic household budget",
                source.assumptions(),
                source.baseline()));
    var budget =
        costs.saveGroup(
            PORTFOLIO_ID, plan, year, null, "Synthetic utilities", new BigDecimal("500"));
    long category = budget.groups().getFirst().categoryId();
    costs.saveYearBudget(
        PORTFOLIO_ID,
        plan,
        year,
        new YearBudget(Map.of(category, new BigDecimal("500")), new BigDecimal("750")));
    costs.saveYearBudget(
        PORTFOLIO_ID,
        plan,
        year + 1,
        new YearBudget(Map.of(category, new BigDecimal("600")), new BigDecimal("850")));
    costs.saveSchedule(
        PORTFOLIO_ID,
        plan,
        year,
        new AnnualCostSchedule(
            List.of(
                new Commitment(
                    category,
                    "Utilities due",
                    Frequency.MONTHLY,
                    5,
                    new BigDecimal("90"),
                    null,
                    null),
                new Commitment(
                    category,
                    "External estimate",
                    Frequency.EXTERNAL_MONTHLY,
                    null,
                    new BigDecimal("25"),
                    new BigDecimal("20"),
                    new BigDecimal("30")))));
    addSyntheticUtilityBooking(year, category);

    runScenario(
        page -> {
          String url =
              baseUrl()
                  + "/portfolios/"
                  + PORTFOLIO_ID
                  + "/simulation/annual-costs?planId="
                  + plan
                  + "&year="
                  + year
                  + "&month=1";
          assertThat(page.navigate(url).status()).isEqualTo(200);
          var region =
              page.getByRole(
                  AriaRole.REGION,
                  new Page.GetByRoleOptions().setName("Recurring budget tracking table"));
          var row =
              region
                  .getByRole(AriaRole.ROW)
                  .filter(new Locator.FilterOptions().setHasText("Synthetic utilities"));
          assertThat(row.innerText()).contains("115", "61");
          assertThat(row.getByRole(AriaRole.LINK).first().getAttribute("href"))
              .contains("spendingBucket=RECURRING", "linkedCategoryId=" + category);
          page.evaluate("localStorage.setItem('investory.theme','light')");
          page.reload();
          assertThat(page.locator("html").getAttribute("data-theme")).isEqualTo("light");
          page.screenshot(
              new Page.ScreenshotOptions()
                  .setPath(ARTIFACT_DIRECTORY.resolve("annual-budget-desktop-light.png"))
                  .setFullPage(true));

          page.setViewportSize(390, 844);
          page.evaluate("localStorage.setItem('investory.theme','dark')");
          page.reload();
          assertThat(page.locator("html").getAttribute("data-theme")).isEqualTo("dark");
          assertThat(region.evaluate("r => r.scrollWidth > r.clientWidth")).isEqualTo(true);
          page.locator("#tracking-month").selectOption("2");
          page.getByRole(
                  AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Show").setExact(true))
              .click();
          page.waitForURL("**month=2*");
          assertThat(row.innerText()).contains("115", "61");
          page.screenshot(
              new Page.ScreenshotOptions()
                  .setPath(ARTIFACT_DIRECTORY.resolve("annual-budget-mobile-dark.png"))
                  .setFullPage(true));

          assertThat(
                  page.navigate(
                          url.replace("&year=" + year, "&year=" + (year + 1))
                              + "&history=true&selectedScenario=OPTIMISTIC&planningDisplayCurrency=PLN")
                      .status())
              .isEqualTo(200);
          var historical =
              page.getByRole(
                  AriaRole.REGION, new Page.GetByRoleOptions().setName(year + " spending history"));
          var previous =
              page.getByRole(
                  AriaRole.REGION,
                  new Page.GetByRoleOptions().setName((year - 1) + " spending history"));
          assertThat(previous.innerText()).contains("No observed spending data");
          assertThat(historical.innerText()).contains("Incomplete or unverified coverage");
          var historicalRow =
              historical
                  .getByRole(AriaRole.ROW)
                  .filter(new Locator.FilterOptions().setHasText("Synthetic utilities"));
          assertThat(historicalRow.innerText()).contains("7", "200", "61", "-99.2%");
          page.locator("#history-unit").selectOption("true");
          page.getByRole(
                  AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Show").setExact(true))
              .click();
          assertThat(historicalRow.innerText()).contains("600", "5.08", "-99.2%");
          assertThat(historical.innerText()).contains("850");
          page.screenshot(
              new Page.ScreenshotOptions()
                  .setPath(ARTIFACT_DIRECTORY.resolve("annual-budget-history-mobile-dark.png"))
                  .setFullPage(true));
          var detail = historicalRow.getByRole(AriaRole.LINK).first();
          assertThat(detail.getAttribute("href"))
              .contains(
                  "/annual-bank-review/" + year,
                  "budgetYear=" + (year + 1),
                  "planningDisplayCurrency=PLN",
                  "selectedScenario=OPTIMISTIC",
                  "estimated=false",
                  "linkedCategoryId=" + category);
          detail.click();
          PlaywrightAssertions.assertThat(
                  page.getByText(
                      "Synthetic utility bill", new Page.GetByTextOptions().setExact(true)))
              .isVisible();
          page.getByRole(
                  AriaRole.LINK,
                  new Page.GetByRoleOptions().setName("Back to historical comparison"))
              .click();
          assertThat(page.locator("#history-unit").inputValue()).isEqualTo("true");
        });
  }

  private void addSyntheticUtilityBooking(int year, long category) {
    var date = LocalDate.of(year, 1, 5);
    Long account =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_account (profile_id, external_account_id, currency)
        VALUES (?, 'synthetic-tracking-account', 'PLN') RETURNING id
        """,
            Long.class,
            PORTFOLIO_ID);
    Long statement =
        jdbc.queryForObject(
            """
        INSERT INTO investory.bank_ledger_statement
          (account_id, source_sha256, period_start, period_end, opening_balance, closing_balance, transaction_count)
        VALUES (?, ?, ?, ?, 200, 139, 1) RETURNING id
        """,
            Long.class,
            account,
            "c".repeat(64),
            date.withDayOfMonth(1),
            date.withDayOfMonth(31));
    jdbc.update(
        """
        INSERT INTO investory.bank_ledger_transaction
          (statement_id, source_ordinal, booking_date, operation_date, description, signed_amount, balance_after)
        VALUES (?, 1, ?, ?, 'Synthetic utility bill', -61, 139)
        """,
        statement,
        date,
        date);
    jdbc.update(
        "INSERT INTO investory.bank_review_decision (statement_id, source_ordinal, kind) VALUES (?, 1, 'SPENDING')",
        statement);
    jdbc.update(
        """
        INSERT INTO investory.bank_spending_assignment
          (statement_id, source_ordinal, portfolio_id, category_id, treatment)
        VALUES (?, 1, ?, ?, 'RECURRING')
        """,
        statement,
        PORTFOLIO_ID,
        category);
  }

  @DisplayName("plans And Events Can Be Created Edited Simulated And Removed Through The Ui")
  @Test
  void plansAndEventsCanBeCreatedEditedSimulatedAndRemovedThroughTheUi() {
    runScenario(
        page -> {
          PlanData first =
              new PlanData(
                  HappyInvestorPlanFacts.NAME + " CRUD",
                  "2024",
                  "40",
                  "60",
                  "85",
                  "3000",
                  "500",
                  "2.5",
                  "2.5",
                  "2.5",
                  "7500",
                  "1000",
                  "2000",
                  "67",
                  "4",
                  "7",
                  "2",
                  "5",
                  "25",
                  true);
          PlanData second =
              new PlanData(
                  "UI Simulation Plan Two",
                  "2025",
                  "43",
                  "66",
                  "91",
                  "5432.10",
                  "9876.54",
                  "3.1",
                  "0.8",
                  "2.0",
                  "110000.25",
                  "15000.50",
                  "42000.75",
                  "68",
                  "3.9",
                  "6.8",
                  "3.5",
                  "5.5",
                  "45",
                  false);

          long firstId = createAsNewPlan(page, SOURCE_PLAN_ID, first);
          assertEditorAndDatabase(page, firstId, first, 1, false);
          long secondId = createAsNewPlan(page, firstId, second);
          assertEditorAndDatabase(page, secondId, second, 1, false);

          EventData firstEvent =
              new EventData("2032", "UI kitchen renovation", "45678.90", "ONE_OFF_EXPENSE");
          EventData secondEvent =
              new EventData("2035", "UI inheritance", "98765.40", "ONE_OFF_INCOME");
          long firstEventId = addEvent(page, firstId, firstEvent);
          long secondEventId = addEvent(page, secondId, secondEvent);
          assertEvent(page, firstId, firstEvent);
          assertEvent(page, secondId, secondEvent);

          PlanData edited =
              new PlanData(
                  "UI Simulation Plan One Edited",
                  "2023",
                  "39",
                  "64",
                  "90",
                  "4567.89",
                  "11234.56",
                  "2.7",
                  "1.3",
                  "1.9",
                  "135000.75",
                  "22000.25",
                  "39000.50",
                  "69",
                  "4.8",
                  "8.2",
                  "1.7",
                  "7.2",
                  "70",
                  false);
          editPlan(page, firstId, edited);
          assertEditorAndDatabase(page, firstId, edited, 3, false);
          assertEvent(page, firstId, firstEvent);
          assertCurrentRevisionEvent(firstId, firstEvent);
          assertSimulation(page, firstId, edited);

          removeEvent(page, secondId, secondEventId, secondEvent);
          deletePlan(page, secondId, second.name());
          assertEditorAndDatabase(page, secondId, second, 3, true);
          assertThat(
                  jdbc.queryForObject(
                      "SELECT count(*) FROM investory.retirement_plan_events WHERE plan_id = ?",
                      Integer.class,
                      secondId))
              .isZero();
        });
  }

  private long createAsNewPlan(Page page, long sourcePlanId, PlanData plan) {
    openEditor(page, sourcePlanId);
    fillPlan(page, plan);
    page.locator(".iv-simulation-editor__plan-management > summary").click();
    page.locator("#plan-name").fill(plan.name());
    page.waitForNavigation(() -> clickButton(page, "Save as new plan"));
    assertThat(page.url()).contains("/simulation?").contains("planId=");
    return idByName(plan.name());
  }

  private void editPlan(Page page, long planId, PlanData plan) {
    openEditor(page, planId);
    page.locator(".iv-simulation-editor__plan-management > summary").click();
    page.locator("#plan-name").fill(plan.name());
    fillPlan(page, plan);
    page.waitForNavigation(() -> clickButton(page, "Save plan"));
    assertThat(page.url()).contains("/simulation?").contains("planId=" + planId);
  }

  private void fillPlan(Page page, PlanData plan) {
    fill(page, "#plan-start-year", plan.startYear());
    fill(page, "#age-at-plan-start", plan.ageAtPlanStart());
    fill(page, "#retirement-age", plan.retirementAge());
    fill(page, "#end-age", plan.endAge());
    fill(page, "#monthly-living-costs", plan.monthlyLivingCosts());
    fill(page, "#discretionary-expenses", plan.discretionaryExpenses());
    fill(page, "#inflation", plan.inflation());
    fill(page, "#spending-growth", plan.spendingGrowth());
    fill(page, "#rental-growth", plan.rentalGrowth());
    fill(page, "#employment-income", plan.employmentIncome());
    fill(page, "#pre-retirement-contribution", plan.preRetirementContribution());
    fill(page, "#annual-pension", plan.annualPension());
    fill(page, "#pension-start-age", plan.pensionStartAge());
    fill(page, "#fixed-income-return", plan.fixedIncomeReturn());
    fill(page, "#equity-return", plan.equityReturn());
    fill(page, "#safe-reserve-years", plan.safeReserveYears());
    fill(page, "#equity-harvest-threshold", plan.equityHarvestThreshold());
    fill(page, "#equity-harvest-share", plan.equityHarvestShare());
    page.locator("#emergency-equity").setChecked(plan.emergencyEquity());
  }

  private long addEvent(Page page, long planId, EventData event) {
    openEditor(page, planId);
    page.getByText("+ Add event", new Page.GetByTextOptions().setExact(true)).click();
    Locator form = page.locator(".iv-simulation-editor__event-form");
    form.locator("input[name='year']").fill(event.year());
    form.locator("input[name='name']").fill(event.name());
    form.locator("input[name='amount']").fill(event.amount());
    form.locator("select[name='type']").selectOption(event.type());
    form.getByRole(AriaRole.BUTTON).click();
    assertThat(page.url()).contains("/simulation/plan/edit").contains("planId=" + planId);
    return jdbc.queryForObject(
        "SELECT id FROM investory.retirement_plan_events WHERE plan_id = ? AND name = ?",
        Long.class,
        planId,
        event.name());
  }

  private void removeEvent(Page page, long planId, long eventId, EventData event) {
    openEditor(page, planId);
    Locator row = eventRow(page, event.name());
    row.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Remove")).click();
    assertThat(eventRow(page, event.name()).count()).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM investory.retirement_plan_events "
                    + "WHERE plan_id = ? AND name = ?",
                Integer.class,
                planId,
                event.name()))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM investory.retirement_plan_events WHERE id = ?",
                Integer.class,
                eventId))
        .isZero();
  }

  private void deletePlan(Page page, long planId, String name) {
    openEditor(page, planId);
    page.locator(".iv-simulation-editor__plan-management > summary").click();
    clickButton(page, "Delete plan");
    assertThat(page.url()).contains("/simulation/plan/edit");
    assertThat(
            page.getByRole(AriaRole.COMBOBOX, new Page.GetByRoleOptions().setName("Active plan"))
                .locator("option")
                .allTextContents())
        .doesNotContain(name);
  }

  private void assertEditorAndDatabase(
      Page page, long planId, PlanData plan, int ignoredSaveCount, boolean archived) {
    if (!archived) {
      openEditor(page, planId);
      page.locator(".iv-simulation-editor__plan-management > summary").click();
      assertThat(page.locator("#plan-name").inputValue()).isEqualTo(plan.name());
      assertInput(page, "#plan-start-year", plan.startYear());
      assertInput(page, "#age-at-plan-start", plan.ageAtPlanStart());
      assertInput(page, "#retirement-age", plan.retirementAge());
      assertInput(page, "#end-age", plan.endAge());
      assertInput(page, "#monthly-living-costs", plan.monthlyLivingCosts());
      assertInput(page, "#discretionary-expenses", plan.discretionaryExpenses());
      assertInput(page, "#inflation", plan.inflation());
      assertInput(page, "#spending-growth", plan.spendingGrowth());
      assertInput(page, "#rental-growth", plan.rentalGrowth());
      assertThat(page.locator("#manual-rental-income").count()).isZero();
      assertThat(page.locator("#manual-bond-cash-income").count()).isZero();
      assertThat(page.locator("#rental-income-mode").count()).isZero();
      assertThat(page.locator("#bond-cash-income-mode").count()).isZero();
      assertInput(page, "#employment-income", plan.employmentIncome());
      assertInput(page, "#pre-retirement-contribution", plan.preRetirementContribution());
      assertInput(page, "#annual-pension", plan.annualPension());
      assertInput(page, "#pension-start-age", plan.pensionStartAge());
      assertInput(page, "#fixed-income-return", plan.fixedIncomeReturn());
      assertInput(page, "#equity-return", plan.equityReturn());
      assertInput(page, "#safe-reserve-years", plan.safeReserveYears());
      assertInput(page, "#equity-harvest-threshold", plan.equityHarvestThreshold());
      assertInput(page, "#equity-harvest-share", plan.equityHarvestShare());
      assertThat(page.locator("#emergency-equity").isChecked()).isEqualTo(plan.emergencyEquity());
    }

    Map<String, Object> row =
        jdbc.queryForMap("SELECT * FROM investory.retirement_plans WHERE id = ?", planId);
    assertThat(row.get("name")).isEqualTo(plan.name());
    assertThat(row.get("portfolio_id")).isEqualTo(PORTFOLIO_ID);
    assertThat(row.get("archived")).isEqualTo(archived);
    assertThat(row.get("created_at")).isNotNull();
    assertThat(row.get("updated_at")).isNotNull();
    assertPlanRow(row, plan);
    assertThat(row.get("baseline_as_of_year")).isNotNull();
  }

  private void assertPlanRow(Map<String, Object> row, PlanData plan) {
    if (row.containsKey("name")) assertThat(row.get("name")).isEqualTo(plan.name());
    assertThat(((java.sql.Date) row.get("birth_date")).toLocalDate())
        .isEqualTo(
            LocalDate.of(
                Integer.parseInt(plan.startYear()) - Integer.parseInt(plan.ageAtPlanStart()),
                1,
                1));
    assertThat(row.get("effective_year")).isEqualTo(Integer.valueOf(plan.startYear()));
    assertThat(row.get("end_age")).isEqualTo(Integer.valueOf(plan.endAge()));
    assertThat(row.get("retirement_age")).isEqualTo(Integer.valueOf(plan.retirementAge()));
    assertCanonical(row.get("annual_employment_income"), plan.employmentIncome());
    assertCanonical(
        row.get("annual_pre_retirement_contribution"), plan.preRetirementContribution());
    assertCanonicalMonthlyAnnual(row.get("annual_living_expenses"), plan.monthlyLivingCosts());
    assertCanonical(row.get("annual_discretionary_expenses"), plan.discretionaryExpenses());
    assertRate(row.get("inflation_rate"), plan.inflation());
    assertRate(row.get("rental_income_growth_rate"), plan.rentalGrowth());
    assertRate(row.get("spending_growth_rate"), plan.spendingGrowth());
    assertThat(row.get("funding_strategy")).isEqualTo("RESERVE_AND_HARVEST");
    assertDecimal(row.get("safe_reserve_years"), plan.safeReserveYears());
    assertRate(row.get("equity_harvest_minimum_return_rate"), plan.equityHarvestThreshold());
    assertRate(row.get("equity_gain_harvest_rate"), plan.equityHarvestShare());
    assertThat(row.get("allow_emergency_equity_withdrawal")).isEqualTo(plan.emergencyEquity());
    assertRate(row.get("fixed_income_return_rate"), plan.fixedIncomeReturn());
    assertRate(row.get("equity_return_rate"), plan.equityReturn());
    assertThat(row.get("pension_start_age")).isEqualTo(Integer.valueOf(plan.pensionStartAge()));
    assertCanonical(row.get("annual_pension"), plan.annualPension());
    assertRate(row.get("capital_gain_tax_rate"), "0");
    assertThat(row.get("funding_order")).isEqualTo("CASH,BONDS,STOCKS");
    assertThat(row.get("expense_profile")).isEqualTo("");
  }

  private void assertEvent(Page page, long planId, EventData event) {
    openEditor(page, planId);
    Locator row = eventRow(page, event.name());
    assertThat(row.count()).isEqualTo(1);
    assertThat(row.textContent()).contains(event.year(), event.name());
    Map<String, Object> db =
        jdbc.queryForMap(
            "SELECT * FROM investory.retirement_plan_events WHERE plan_id = ? AND name = ?",
            planId,
            event.name());
    assertThat(db.get("event_year")).isEqualTo(Integer.valueOf(event.year()));
    assertThat(db.get("name")).isEqualTo(event.name());
    assertCanonical(db.get("amount"), event.amount());
    assertThat(db.get("event_type")).isEqualTo(event.type());
    assertThat(db.get("notes")).isEqualTo("");
    assertThat(db.get("created_at")).isNotNull();
  }

  private void assertCurrentRevisionEvent(long planId, EventData event) {
    Map<String, Object> row =
        jdbc.queryForMap(
            "SELECT * FROM investory.retirement_plan_events WHERE plan_id = ? AND name = ?",
            planId,
            event.name());
    assertThat(row.get("event_year")).isEqualTo(Integer.valueOf(event.year()));
    assertCanonical(row.get("amount"), event.amount());
    assertThat(row.get("event_type")).isEqualTo(event.type());
  }

  private void assertSimulation(Page page, long planId, PlanData plan) {
    page.navigate(baseUrl() + "/portfolios/" + PORTFOLIO_ID + "/simulation?&planId=" + planId);
    assertThat(page.title()).contains("Retirement simulation");
    assertThat(page.locator("#simulation-assumptions-form input[name='planId']").inputValue())
        .isEqualTo(String.valueOf(planId));
    assertThat(
            page.locator("#simulation-assumptions-form input[name='selectedScenario']")
                .inputValue())
        .isEqualTo("BASE");
    int firstProjectedAge =
        Integer.parseInt(plan.ageAtPlanStart())
            + Year.now(applicationClock).getValue()
            - Integer.parseInt(plan.startYear())
            + 1;
    assertThat(page.locator(".iv-planning-summary").textContent())
        .contains("Planning horizon", firstProjectedAge + "–" + plan.endAge());
    assertThat(page.locator("#plan-year-selector option").count()).isGreaterThan(1);
    assertThat(page.locator(".iv-simulation-projection-row").count()).isGreaterThan(1);

    page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Conservative")).click();
    assertThat(page.url()).contains("selectedScenario=CONSERVATIVE");
    assertThat(
            page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Conservative"))
                .getAttribute("aria-current"))
        .isEqualTo("page");
  }

  private void openEditor(Page page, long planId) {
    Response response =
        page.navigate(
            baseUrl() + "/portfolios/" + PORTFOLIO_ID + "/simulation/plan/edit?planId=" + planId);
    assertThat(response).as("edit-plan navigation response").isNotNull();
    assertThat(response.status()).as("edit-plan HTTP status").isEqualTo(200);
    assertThat(page.url()).contains("/simulation/plan/edit").contains("planId=" + planId);
    assertThat(page.title()).contains("Edit plan");
  }

  private Locator eventRow(Page page, String name) {
    return page.locator(".iv-simulation-editor__event-row")
        .filter(new Locator.FilterOptions().setHasText(name));
  }

  private long idByName(String name) {
    return jdbc.queryForObject(
        "SELECT id FROM investory.retirement_plans WHERE portfolio_id = ? AND name = ?",
        Long.class,
        PORTFOLIO_ID,
        name);
  }

  private void fill(Page page, String selector, String value) {
    page.locator(selector).fill(value == null ? "" : value);
  }

  private void clickButton(Page page, String name) {
    page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(name).setExact(true))
        .click();
  }

  private void assertInput(Page page, String selector, String expected) {
    String actual = page.locator(selector).inputValue();
    if (expected == null || expected.isBlank()) assertThat(actual).isBlank();
    else assertThat(new BigDecimal(actual)).isEqualByComparingTo(expected);
  }

  private void assertRate(Object actual, String percent) {
    assertDecimal(actual, new BigDecimal(percent).movePointLeft(2).toPlainString());
  }

  private void assertCanonical(Object actual, String displayed) {
    assertDecimal(actual, new BigDecimal(displayed).toPlainString());
  }

  private void assertCanonicalMonthlyAnnual(Object actual, String displayedMonthly) {
    assertDecimal(
        actual, new BigDecimal(displayedMonthly).multiply(BigDecimal.valueOf(12)).toPlainString());
  }

  private void assertDecimal(Object actual, String expected) {
    assertThat(actual).isInstanceOf(BigDecimal.class);
    assertThat(((BigDecimal) actual).subtract(new BigDecimal(expected)).abs())
        .isLessThanOrEqualTo(new BigDecimal("0.0000001"));
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + port;
  }

  private BrowserContext authenticatedContext() {
    return browser.newContext(
        new Browser.NewContextOptions()
            .setHttpCredentials("admin", "change-me-admin")
            .setViewportSize(1440, 1000));
  }

  private void runScenario(Scenario scenario) {
    var failures = new ArrayList<String>();
    try (BrowserContext context = authenticatedContext()) {
      context
          .tracing()
          .start(
              new Tracing.StartOptions().setScreenshots(true).setSnapshots(true).setSources(true));
      Page page = context.newPage();
      page.onPageError(error -> failures.add("page error: " + error));
      page.onConsoleMessage(
          message -> {
            if ("error".equals(message.type())) failures.add("console error: " + message.text());
          });
      page.onRequestFailed(
          request -> {
            String failure = request.failure();
            if (request.url().startsWith(baseUrl())
                && (failure == null || !failure.contains("ERR_ABORTED")))
              failures.add("request failed: " + request.method() + " " + request.url());
          });
      try {
        scenario.run(page);
        assertThat(failures).isEmpty();
        context.tracing().stop();
      } catch (AssertionError | RuntimeException failure) {
        saveFailureArtifacts(page, context);
        throw failure;
      }
    }
  }

  private void saveFailureArtifacts(Page page, BrowserContext context) {
    try {
      Files.createDirectories(ARTIFACT_DIRECTORY);
      page.screenshot(
          new Page.ScreenshotOptions()
              .setPath(ARTIFACT_DIRECTORY.resolve("plan-simulation-crud.png"))
              .setFullPage(true));
      Files.writeString(ARTIFACT_DIRECTORY.resolve("plan-simulation-crud.html"), page.content());
      context
          .tracing()
          .stop(
              new Tracing.StopOptions()
                  .setPath(ARTIFACT_DIRECTORY.resolve("plan-simulation-crud-trace.zip")));
    } catch (IOException | RuntimeException ignored) {
      // Preserve the original test failure.
    }
  }

  @FunctionalInterface
  private interface Scenario {
    void run(Page page);
  }

  private record EventData(String year, String name, String amount, String type) {}

  private record PlanData(
      String name,
      String startYear,
      String ageAtPlanStart,
      String retirementAge,
      String endAge,
      String monthlyLivingCosts,
      String discretionaryExpenses,
      String inflation,
      String spendingGrowth,
      String rentalGrowth,
      String employmentIncome,
      String preRetirementContribution,
      String annualPension,
      String pensionStartAge,
      String fixedIncomeReturn,
      String equityReturn,
      String safeReserveYears,
      String equityHarvestThreshold,
      String equityHarvestShare,
      boolean emergencyEquity) {}
}
