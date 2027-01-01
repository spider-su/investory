package com.smartbox.investory.ui;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Tracing;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.LoadState;
import com.smartbox.investory.testsupport.FastDatabaseTest;
import com.smartbox.investory.testsupport.happyinvestor.HappyInvestorLongTermFacts;
import com.smartbox.investory.testsupport.happyinvestor.HappyInvestorTestData;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "investory.time.fixed-instant=2025-12-31T12:00:00Z")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Long Term Asset Crud UI")
class LongTermAssetCrudUiIT extends FastDatabaseTest {
  private static final Path ARTIFACT_DIRECTORY =
      Path.of("target", "ui-test-results", "long-term-assets");
  private static final long PORTFOLIO_ID = HappyInvestorTestData.PORTFOLIO_ID;

  @Value("${local.server.port}")
  private int port;

  @Autowired private JdbcTemplate jdbc;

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
  void editDraftWithoutChangingActualHoldings() {
    long id =
        jdbc.queryForObject(
            "insert into bond(portfolio_id,name,currency,value,interest_rate,maturity_date) values (?, 'Test ladder', 'USD', 100, 0.045, '2025-12-30') returning id",
            Long.class,
            PORTFOLIO_ID);
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      open(page, "/portfolios/" + PORTFOLIO_ID + "/long-term-assets");
      page.getByText("Bond reinvestment drafts").first().click();
      var card =
          page.locator("section").filter(new Locator.FilterOptions().setHasText("Test ladder"));
      assertThat(card.locator("h2")).containsText("USD");
      var value = card.locator("[name=value]");
      var rate = card.locator("[name=rate]");
      var maturity = card.locator("[name=maturity]");
      assertThat(new BigDecimal(rate.inputValue())).isEqualByComparingTo("4.5");
      for (String amount : java.util.List.of("90", "100")) {
        value.fill(amount);
        rate.fill("5.125");
        maturity.fill("2031-06-30");
        card.getByText("Save draft").click();
        assertThat(page.getByRole(AriaRole.STATUS)).containsText("Draft saved");
        assertThat(new BigDecimal(value.inputValue())).isEqualByComparingTo(amount);
        assertThat(new BigDecimal(rate.inputValue())).isEqualByComparingTo("5.125");
        assertThat(maturity).hasValue("2031-06-30");
        assertThat(card.getByText("Confirm reinvestment")).isVisible();
        assertThat(
                jdbc.queryForObject(
                    "select value from bond where id=? and archived_at is null",
                    BigDecimal.class,
                    id))
            .isEqualByComparingTo("100");
      }
      card.getByText("Confirm reinvestment").click();
      assertThat(page.getByRole(AriaRole.STATUS)).containsText("Reinvestment confirmed");
      assertThat(card.getByText("Confirm reinvestment")).hasCount(0);
      assertThat(
              jdbc.queryForObject(
                  "select interest_rate from bond where name='Test ladder' and portfolio_id=? and archived_at is null",
                  BigDecimal.class,
                  PORTFOLIO_ID))
          .isEqualByComparingTo("0.05125");
    } finally {
      jdbc.update("delete from bond_reinvestment_draft where source_bond_id=?", id);
      jdbc.update(
          "delete from bond where portfolio_id=? and name='Test ladder' and (id=? or notes=?)",
          PORTFOLIO_ID,
          id,
          "Reinvestment of bond " + id);
    }
  }

  @Test
  @DisplayName("canonical property flow preserves facts and rental contract editing")
  void canonicalPropertyFlowPreservesFactsAndRentalContracts() throws IOException {
    try (BrowserContext context = authenticatedContext()) {
      context
          .tracing()
          .start(
              new Tracing.StartOptions().setScreenshots(true).setSnapshots(true).setSources(true));
      Page page = context.newPage();
      try {
        open(page, "/portfolios/" + PORTFOLIO_ID + "/long-term-assets");

        var cashReserve = page.locator("#cash-reserves");
        assertThat(cashReserve.textContent())
            .contains("Cash reserve", "Value", "Net income", "Net yield", "Tax / year");

        page.locator("#real-estate .iv-planning-section__header").click();
        assertThat(page.locator("#real-estate").textContent())
            .contains("Property tax + insurance / month");
        page.getByRole(
                AriaRole.LINK,
                new Page.GetByRoleOptions()
                    .setName(HappyInvestorTestData.APARTMENT_A_NAME)
                    .setExact(true))
            .click();
        assertCanonicalPropertyUrl(page, HappyInvestorLongTermFacts.APARTMENT_A_ID);
        assertThat(page.locator("body").textContent())
            .contains(
                HappyInvestorTestData.APARTMENT_A_NAME,
                "Monthly net income",
                "Net income yield",
                "Rental contracts",
                "Property settings",
                "Monthly tax base",
                "Tax rate",
                "Tax / year",
                "Tax / month",
                "3,200 PLN",
                "8.5%",
                "3,264 PLN",
                "272 PLN");

        page.locator("#property-settings").evaluate("element => element.open = true");
        assertThat(page.locator("label[for='tax-base']")).hasText("Monthly rental tax base");
        assertThat(page.locator("#tax-base").inputValue()).isEqualTo("3200");
        assertThat(page.locator("#property-value").inputValue()).isEqualTo("400000");
        assertThat(page.locator("#purchase-date").inputValue())
            .isEqualTo(HappyInvestorLongTermFacts.ACQUISITION_DATE.toString());
        assertThat(page.locator("#land-register-number").inputValue())
            .isEqualTo("TEST-LAND-REGISTER-001");
        assertThat(page.locator("#property-notes").inputValue())
            .isEqualTo("Happy Investor canonical profile");

        page.locator("#property-name").fill(HappyInvestorTestData.APARTMENT_A_NAME + " UI");
        submit(page, page.locator("#property-settings button[type='submit']"));
        assertCanonicalPropertyUrl(page, HappyInvestorLongTermFacts.APARTMENT_A_ID);
        assertThat(page.locator(".iv-property-hero h1"))
            .hasText(HappyInvestorTestData.APARTMENT_A_NAME + " UI");
        assertThat(
                jdbc.queryForMap(
                    "SELECT acquisition_date, land_register_number, notes FROM investory.real_estate WHERE id = ?",
                    HappyInvestorLongTermFacts.APARTMENT_A_ID))
            .containsEntry("land_register_number", "TEST-LAND-REGISTER-001")
            .containsEntry("notes", "Happy Investor canonical profile")
            .containsEntry(
                "acquisition_date",
                java.sql.Date.valueOf(HappyInvestorLongTermFacts.ACQUISITION_DATE));
        assertThat(
                jdbc.queryForObject(
                    "SELECT tax_base FROM investory.real_estate WHERE id = ?",
                    BigDecimal.class,
                    HappyInvestorLongTermFacts.APARTMENT_A_ID))
            .isEqualByComparingTo(HappyInvestorLongTermFacts.APARTMENT_A_MONTHLY_TAX_BASE);

        page.locator("#property-settings").evaluate("element => element.open = true");
        page.locator("#property-name").fill(HappyInvestorTestData.APARTMENT_A_NAME);
        submit(page, page.locator("#property-settings button[type='submit']"));
        assertCanonicalPropertyUrl(page, HappyInvestorLongTermFacts.APARTMENT_A_ID);
        assertThat(page.locator(".iv-property-hero h1"))
            .hasText(HappyInvestorTestData.APARTMENT_A_NAME);

        page.locator("[data-edit-contract]").first().click();
        var edit = page.locator("[data-contract-edit]").first();
        assertThat(edit).isVisible();
        assertThat(edit.locator("label[for$='-other-income']")).hasText("Other income");
        assertThat(edit.locator("label[for$='-other-expense']")).hasText("Other expense");
        edit.locator("[name='otherIncome']")
            .fill(HappyInvestorTestData.APARTMENT_A_MONTHLY_RENT.toPlainString());
        edit.locator("[name='otherExpense']")
            .fill(HappyInvestorTestData.APARTMENT_B1_MONTHLY_RENT.toPlainString());
        edit.locator("[name='otherExpensePaidByTenant']").selectOption("true");
        submit(page, edit.locator("button[type='submit']"));
        assertCanonicalPropertyUrl(page, HappyInvestorLongTermFacts.APARTMENT_A_ID);
        assertThat(page.locator("[data-contract-read]").first()).containsText("Paid by tenant");
        assertThat(page.locator("[data-contract-read]").first().textContent())
            .contains("Other income", "Other expense", "Paid by tenant");

        page.locator("[data-edit-contract]").first().click();
        edit = page.locator("[data-contract-edit]").first();
        edit.locator("[name='otherIncome']").fill("");
        edit.locator("[name='otherExpense']").fill("");
        edit.locator("[name='otherExpensePaidByTenant']").selectOption("false");
        submit(page, edit.locator("button[type='submit']"));
        assertCanonicalPropertyUrl(page, HappyInvestorLongTermFacts.APARTMENT_A_ID);
        assertThat(page.locator("[data-contract-read]").first()).not().containsText("Other income");
        assertThat(page.locator("[data-contract-read]").first())
            .not()
            .containsText("Other expense");

        open(
            page,
            "/portfolios/"
                + PORTFOLIO_ID
                + "/long-term-assets/"
                + HappyInvestorLongTermFacts.APARTMENT_A_ID
                + "/real-estate#rental-contracts");
        assertCanonicalPropertyUrl(page, HappyInvestorLongTermFacts.APARTMENT_A_ID);

        open(page, "/portfolios/" + PORTFOLIO_ID + "/long-term-assets/new/real-estate");
        assertThat(page.locator("main").getAttribute("class"))
            .contains("iv-app", "iv-planning-page");
        page.locator("#property-create-name")
            .fill(HappyInvestorTestData.APARTMENT_A_NAME + " copy");
        page.locator("#property-create-currency")
            .selectOption(HappyInvestorTestData.REPORTING_CURRENCY.name());
        page.locator("#property-create-value")
            .fill(HappyInvestorTestData.APARTMENT_A_VALUE.toPlainString());
        page.locator("#property-create-date")
            .fill(HappyInvestorLongTermFacts.ACQUISITION_DATE.toString());
        page.locator("#property-create-register").fill("TEST-LAND-REGISTER-001-UI");
        page.locator("#property-create-notes").fill("Happy Investor canonical profile copy");
        submit(
            page,
            page.getByRole(
                AriaRole.BUTTON,
                new Page.GetByRoleOptions().setName("Save property").setExact(true)));
        assertThat(page.url())
            .matches(
                ".*/portfolios/"
                    + PORTFOLIO_ID
                    + "/long-term-assets/[0-9]+/real-estate(?:\\?[^#]*)?$");
        assertThat(page.locator(".iv-property-hero h1"))
            .hasText(HappyInvestorTestData.APARTMENT_A_NAME + " copy");
        assertThat(page.locator("body").textContent())
            .contains(HappyInvestorTestData.APARTMENT_A_NAME + " copy", "Rental contracts");

        String cashName = "UI cash reserve";
        open(page, "/portfolios/" + PORTFOLIO_ID + "/long-term-assets/new/cash-reserve");
        page.locator("#cash-name").fill(cashName);
        page.locator("#cash-currency").selectOption("PLN");
        page.locator("#cash-value").fill("12500");
        page.locator("#cash-date").fill("2025-01-01");
        page.locator("#cash-interest-rate").fill("3.5");
        submit(
            page,
            page.getByRole(
                AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Save cash reserve")));
        assertThat(page.url().split("\\?", 2)[0])
            .endsWith("/portfolios/" + PORTFOLIO_ID + "/long-term-assets");
        page.locator("#cash-reserves .iv-planning-section__header").click();
        long cashId =
            jdbc.queryForObject(
                "SELECT id FROM investory.cash_reserve WHERE name = ?", Long.class, cashName);
        var cashRow =
            page.locator("#cash-reserves tbody tr")
                .filter(new Locator.FilterOptions().setHasText(cashName));
        assertThat(cashRow).hasCount(1);
        cashRow.getByRole(AriaRole.LINK, new Locator.GetByRoleOptions().setName(cashName)).click();
        assertThat(page.locator("#cash-name").inputValue()).isEqualTo(cashName);
        page.locator("#cash-value").fill("13000");
        submit(
            page,
            page.getByRole(
                AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Save cash reserve")));
        assertThat(
                jdbc.queryForObject(
                    "SELECT value FROM investory.cash_reserve WHERE id = ?",
                    BigDecimal.class,
                    cashId))
            .isEqualByComparingTo("13000");

        open(page, "/portfolios/" + PORTFOLIO_ID + "/long-term-assets");
        page.locator("#cash-reserves .iv-planning-section__header").click();
        cashRow =
            page.locator("#cash-reserves tbody tr")
                .filter(new Locator.FilterOptions().setHasText(cashName));
        submit(
            page,
            cashRow.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Archive")));
        assertThat(
                jdbc.queryForObject(
                    "SELECT archived_at FROM investory.cash_reserve WHERE id = ?",
                    java.sql.Date.class,
                    cashId))
            .isEqualTo(java.sql.Date.valueOf("2025-12-31"));
        assertThat(page.locator("#cash-reserves")).not().containsText(cashName);
        open(page, "/portfolios/" + PORTFOLIO_ID + "/long-term-assets?showArchived=true");
        var archived =
            page.locator("section").filter(new Locator.FilterOptions().setHasText(cashName));
        assertThat(archived).hasCount(1);
        submit(
            page,
            archived.getByRole(
                AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Reactivate")));
        assertThat(
                jdbc.queryForObject(
                    "SELECT archived_at FROM investory.cash_reserve WHERE id = ?",
                    java.sql.Date.class,
                    cashId))
            .isNull();
        assertThat(page.locator("#cash-reserves")).containsText(cashName);

        context.tracing().stop();
      } catch (AssertionError | RuntimeException failure) {
        saveFailureArtifacts(page, context);
        throw failure;
      }
    }
  }

  private void open(Page page, String path) {
    String target = baseUrl() + path;
    String previousUrl = page.url();
    var response = page.navigate(target);
    if (response == null) {
      // Playwright returns no response for same-document fragment navigation only.
      assertThat(target).contains("#");
      assertThat(previousUrl.split("#", 2)[0]).isEqualTo(target.split("#", 2)[0]);
      assertThat(page.url()).isEqualTo(target);
      assertThat(page.locator("#rental-contracts")).isVisible();
      return;
    }
    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(200);
  }

  private void submit(Page page, Locator button) {
    // A same-URL redirect can satisfy waitForURL before the POST has even finished.
    String action = button.locator("xpath=ancestor::form").getAttribute("action");
    var response =
        page.waitForResponse(
            candidate ->
                candidate.request().method().equals("POST")
                    && candidate
                        .url()
                        .equals(java.net.URI.create(page.url()).resolve(action).toString()),
            button::click);
    assertThat(response.status()).isBetween(300, 399);
    // The POST response is the synchronization point. A global idle wait is not deterministic
    // because
    // the page may keep analytics or other long-lived requests open.
    page.waitForLoadState(LoadState.DOMCONTENTLOADED);
  }

  private void assertCanonicalPropertyUrl(Page page, long assetId) {
    assertThat(page.url())
        .matches(
            ".*/portfolios/"
                + PORTFOLIO_ID
                + "/long-term-assets/"
                + assetId
                + "/real-estate(?:\\?[^#]*)?(?:#rental-contracts)?$");
    assertThat(page.locator(".iv-property-hero")).isVisible();
  }

  private BrowserContext authenticatedContext() {
    BrowserContext context =
        browser.newContext(
            new Browser.NewContextOptions()
                .setHttpCredentials("admin", "change-me-admin")
                .setViewportSize(1440, 1000));
    context.setDefaultTimeout(Duration.ofSeconds(20).toMillis());
    context.setDefaultNavigationTimeout(Duration.ofSeconds(20).toMillis());
    return context;
  }

  private void saveFailureArtifacts(Page page, BrowserContext context) throws IOException {
    Files.createDirectories(ARTIFACT_DIRECTORY);
    page.screenshot(
        new Page.ScreenshotOptions()
            .setPath(ARTIFACT_DIRECTORY.resolve("canonical-property-flow.png"))
            .setFullPage(true));
    Files.writeString(ARTIFACT_DIRECTORY.resolve("canonical-property-flow.html"), page.content());
    context
        .tracing()
        .stop(
            new Tracing.StopOptions()
                .setPath(ARTIFACT_DIRECTORY.resolve("canonical-property-flow-trace.zip")));
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + port;
  }
}
