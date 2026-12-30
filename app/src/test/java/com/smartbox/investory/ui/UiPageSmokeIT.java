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
import com.microsoft.playwright.options.FilePayload;
import com.microsoft.playwright.options.SelectOption;
import com.smartbox.investory.testsupport.FastDatabaseTest;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Year;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "app.security.csrf-protection-required=true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("UI Page Smoke")
class UiPageSmokeIT extends FastDatabaseTest {

  private static final Path ARTIFACT_DIRECTORY = Path.of("target", "ui-test-results");

  @Value("${local.server.port}")
  private int port;

  @Autowired private Clock applicationClock;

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

  private static void openBankAdvanced(Page page) {
    var details = page.locator("#bank-advanced");
    if (details.getAttribute("open") == null) details.locator(":scope > summary").click();
  }

  private void captureBankReview(Page page, String suffix) throws IOException {
    var label = System.getProperty("bank.review.screenshots");
    if (label == null) return;
    var directory = Path.of("target", "ui-test-results", "bank-review-" + label + suffix);
    Files.createDirectories(directory);
    try {
      for (var viewport : List.of(new int[] {1440, 900}, new int[] {390, 844})) {
        page.setViewportSize(viewport[0], viewport[1]);
        for (var theme : List.of("light", "dark")) {
          page.evaluate("(theme) => localStorage.setItem('investory.theme', theme)", theme);
          page.reload();
          PlaywrightAssertions.assertThat(page.locator("html")).hasAttribute("data-theme", theme);
          if ("after".equals(label)) {
            assertThat(page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"))
                .as("bank review fits viewport %d in %s mode", viewport[0], theme)
                .isEqualTo(true);
          }
          page.screenshot(
              new Page.ScreenshotOptions()
                  .setFullPage(true)
                  .setPath(directory.resolve(viewport[0] + "-" + theme + ".png")));
        }
      }
    } finally {
      page.setViewportSize(1440, 900);
      page.evaluate("localStorage.removeItem('investory.theme')");
      page.reload();
    }
  }

  @Test
  void importsAndClassifiesBankStatementThroughCsrfProtectedForms() throws IOException {
    String reviewUrl = baseUrl() + "/portfolios/2/annual-bank-review/2025";
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      assertThat(page.navigate(reviewUrl).status()).isEqualTo(200);
      PlaywrightAssertions.assertThat(page.getByText("No transactions booked this year."))
          .isVisible();
      if ("before".equals(System.getProperty("bank.review.screenshots"))) {
        PlaywrightAssertions.assertThat(page.locator("#bank-import-title"))
            .hasText("Import mBank statement");
        captureBankReview(page, "");
        return;
      }
      captureBankReview(page, "");
      PlaywrightAssertions.assertThat(page.locator("#bank-funding-title")).isHidden();
      PlaywrightAssertions.assertThat(page.locator("#bank-workflow-status"))
          .containsText("No verified statements");
      var upload = page.locator("#bank-import form[action$='/statements']");
      var accountOptions = upload.locator("select[name='accountId'] option[value]:not([value=''])");
      var existingAccounts =
          accountOptions.all().stream().map(option -> option.getAttribute("value")).toList();
      openBankAdvanced(page);
      page.getByText("Register an account or transfer destination").click();
      var registration = page.locator("form[action$='/accounts']");
      registration.locator("input[name='account']").fill("00000000000000000000000000");
      registration
          .getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Register"))
          .click();
      assertThat(URI.create(page.url()).getPath()).isEqualTo(URI.create(reviewUrl).getPath());

      PlaywrightAssertions.assertThat(accountOptions).hasCount(existingAccounts.size() + 1);
      var newAccounts =
          accountOptions.all().stream()
              .map(option -> option.getAttribute("value"))
              .filter(account -> !existingAccounts.contains(account))
              .toList();
      assertThat(newAccounts).hasSize(1);
      upload
          .locator("input[name='file']")
          .setInputFiles(
              new FilePayload(
                  "synthetic.csv",
                  "text/csv",
                  """
              #Za okres:
              2025-01-01;2025-01-31
              #Na rachunku:
              00000000000000000000000000
              #Waluta;PLN
              #Saldo pocz\u0105tkowe;50,00
              #Data operacji;#Data ksi\u0119gowania;#Opis operacji;#Kwota;#Saldo po operacji;#Numer konta
              2025-01-02;2025-01-03;Synthetic purchase;-5,00;45,00;MT00 AAAA 0000 0000 0000 0000 0000 000
              #Liczba operacji;1
              #Suma uzna\u0144;0,00
              #Suma obci\u0105\u017ce\u0144;-5,00
              #Saldo ko\u0144cowe;45,00
              """
                      .getBytes(Charset.forName("windows-1250"))));
      upload.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Preview")).click();
      PlaywrightAssertions.assertThat(page.locator("#bank-statement-preview"))
          .containsText("1 new bookings, 0 duplicate bookings");
      PlaywrightAssertions.assertThat(page.getByText("No transactions booked this year."))
          .isVisible();
      Response imported =
          page.waitForResponse(
              response ->
                  response.url().equals(reviewUrl + "/statements")
                      && response.request().method().equals("POST"),
              () ->
                  upload
                      .getByText("Import", new Locator.GetByTextOptions().setExact(true))
                      .click());
      assertThat(imported.status()).isEqualTo(302);
      PlaywrightAssertions.assertThat(
              page.getByText(
                  "1 new bookings, 0 duplicate bookings.",
                  new Page.GetByTextOptions().setExact(false)))
          .isVisible();
      PlaywrightAssertions.assertThat(page.locator("#bank-workflow-status"))
          .containsText("31 of 365 days");
      captureBankReview(page, "-populated");
      openBankAdvanced(page);
      page.locator("#bank-planning-title").click();
      PlaywrightAssertions.assertThat(page.getByText("Incomplete statement coverage")).isVisible();
      var booked = page.locator("#bank-transaction-review tbody");
      var bulk = page.locator("#bank-bulk-actions");
      assertThat(booked.textContent())
          .contains("Synthetic purchase", "Needs review")
          .doesNotContain("MT00 AAAA 0000 0000 0000 0000 0000 000");
      var scopes =
          page.getByRole(
              AriaRole.NAVIGATION, new Page.GetByRoleOptions().setName("Transaction scope"));
      PlaywrightAssertions.assertThat(scopes.getByText("Needs classification 1"))
          .hasAttribute("aria-current", "true");
      scopes.getByText("All 1").click();
      page.locator("#bank-filter-description").fill("synthetic");
      page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Filter transactions"))
          .click();
      scopes.getByText("Needs classification 1").click();
      PlaywrightAssertions.assertThat(scopes.getByText("Needs classification 1"))
          .hasAttribute("aria-current", "true");
      PlaywrightAssertions.assertThat(page.locator("#bank-filter-description"))
          .hasValue("synthetic");
      PlaywrightAssertions.assertThat(booked.locator("tr")).hasCount(1);
      assertThat(page.navigate(reviewUrl + "?unresolved=true&kind=SPENDING").status())
          .isEqualTo(200);
      PlaywrightAssertions.assertThat(booked).containsText("Synthetic purchase");
      scopes.getByText("All 1").click();
      page.locator("#bank-filter-description").fill("synthetic");
      page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Filter transactions"))
          .click();
      page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Select all 1 filtered"))
          .click();
      PlaywrightAssertions.assertThat(page.locator("#bank-selection-count"))
          .containsText("1 selected");
      bulk.locator("select[name='classification']").selectOption("INCOME");
      PlaywrightAssertions.assertThat(page.locator("#bank-classification-rental")).isHidden();
      PlaywrightAssertions.assertThat(page.locator("#bank-spending-category")).isHidden();
      bulk.getByRole(
              AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Apply to selected rows"))
          .click();
      PlaywrightAssertions.assertThat(
              page.getByText(
                  "The selected bookings do not qualify",
                  new Page.GetByTextOptions().setExact(false)))
          .isVisible();
      PlaywrightAssertions.assertThat(page.locator("#bank-filter-description"))
          .hasValue("synthetic");
      openBankAdvanced(page);
      page.locator("#bank-spending-rules-title").click();
      page.locator("#new-spending-category").fill("Synthetic personal costs");
      page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Add category")).click();
      scopes.getByText("All 1").click();
      booked.locator("input[name='selected']").check();
      bulk.locator("select[name='classification']").selectOption("SPENDING");
      page.locator("#bank-spending-category")
          .selectOption(new SelectOption().setLabel("Synthetic personal costs"));
      page.locator("#bank-spending-treatment").selectOption("ANNUAL_EXTRA");
      page.getByRole(AriaRole.CHECKBOX, new Page.GetByRoleOptions().setName("Save spending link"))
          .check();
      bulk.getByRole(
              AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Apply to selected rows"))
          .click();
      PlaywrightAssertions.assertThat(booked).containsText("Synthetic personal costs");
      PlaywrightAssertions.assertThat(booked).containsText("Annual extra");
      PlaywrightAssertions.assertThat(booked).containsText("SPENDING");

      openBankAdvanced(page);
      page.locator("#bank-spending-rules-title").click();
      page.locator("#spending-rule-category")
          .selectOption(new SelectOption().setLabel("Synthetic personal costs"));
      page.locator("#spending-rule-title").fill("Future synthetic purchase");
      page.locator("#spending-rule-source-account").selectOption(newAccounts.getFirst());
      page.locator("#spending-rule-operation").fill("Synthetic card purchase");
      page.locator("#bank-rule-form")
          .getByRole(
              AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Save for future imports"))
          .click();
      PlaywrightAssertions.assertThat(page.getByText("Title: EXACT future synthetic purchase"))
          .isVisible();

      assertThat(
              page.navigate(baseUrl() + "/portfolios/2/simulation/annual-costs?year=2025").status())
          .isEqualTo(200);
      page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Planned vs. actual"))
          .click();
      PlaywrightAssertions.assertThat(
              page.getByText(
                  "Statement coverage is incomplete.", new Page.GetByTextOptions().setExact(false)))
          .isVisible();
      PlaywrightAssertions.assertThat(
              page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("5 booked")))
          .isVisible();
      PlaywrightAssertions.assertThat(page.locator("#spending-month")).isHidden();
      var annualUrl = page.url();
      page.locator("#spending-window").selectOption("MONTH");
      PlaywrightAssertions.assertThat(page.locator("#spending-month")).isVisible();
      assertThat(page.url()).isEqualTo(annualUrl);
      page.locator("#spending-month").selectOption("1");
      page.waitForURL("**month=1");
      PlaywrightAssertions.assertThat(
              page.getByText(
                  "Period totals compare recurring costs only.",
                  new Page.GetByTextOptions().setExact(false)))
          .isVisible();
      page.locator("#spending-window").selectOption("FULL_YEAR");
      page.waitForURL("**window=FULL_YEAR");

      Path monitoringEvidence = Path.of("target", "ui-test-results", "spending-monitoring");
      Files.createDirectories(monitoringEvidence);
      for (var viewport : List.of(new int[] {1440, 1000}, new int[] {390, 844})) {
        page.setViewportSize(viewport[0], viewport[1]);
        for (var theme : List.of("light", "dark")) {
          page.evaluate("(theme) => localStorage.setItem('investory.theme', theme)", theme);
          assertThat(page.reload().status()).isEqualTo(200);
          PlaywrightAssertions.assertThat(page.locator("html")).hasAttribute("data-theme", theme);
          PlaywrightAssertions.assertThat(
                  page.getByRole(
                      AriaRole.HEADING, new Page.GetByRoleOptions().setName("Planned vs. actual")))
              .isVisible();
          assertThat(page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"))
              .isEqualTo(true);
          assertThat(
                  page.evaluate(
                      """
              () => {
                const [plan, next] = document.querySelectorAll('.iv-planning-summary__item');
                return plan.querySelector('strong').getBoundingClientRect().right
                  <= next.getBoundingClientRect().left + 1;
              }
              """))
              .isEqualTo(true);
          if (viewport[0] == 390) {
            var table =
                page.getByRole(
                    AriaRole.REGION,
                    new Page.GetByRoleOptions().setName("Spending comparison table"));
            assertThat(
                    table.evaluate(
                        """
                        region => [...region.querySelectorAll('thead th')].every(heading =>
                          heading.getBoundingClientRect().right <= region.getBoundingClientRect().right + 1
                            && heading.scrollWidth <= heading.clientWidth + 1)
                        """))
                .isEqualTo(true);
            table.focus();
            PlaywrightAssertions.assertThat(table).isFocused();
            table.evaluate("region => region.blur()");
          }
          page.screenshot(
              new Page.ScreenshotOptions()
                  .setFullPage(true)
                  .setPath(
                      monitoringEvidence.resolve(
                          "annual-costs-" + viewport[0] + "-" + theme + ".png")));
        }
      }
      var comparisonUrl = page.url();
      assertThat(
              page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Previous year"))
                  .getAttribute("href"))
          .contains("year=2024", "planId=", "selectedScenario=BASE", "planningDisplayCurrency=PLN");
      page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Historical comparison"))
          .click();
      var history =
          page.getByRole(
              AriaRole.REGION, new Page.GetByRoleOptions().setName("Historical spending totals"));
      PlaywrightAssertions.assertThat(history).containsText("2025");
      PlaywrightAssertions.assertThat(history).containsText("Incomplete evidence");
      page.getByText("2025 annual extras breakdown (period amounts)").click();
      PlaywrightAssertions.assertThat(
              page.locator("details[open]")
                  .filter(new Locator.FilterOptions().setHasText("2025 annual extras breakdown")))
          .containsText("Synthetic personal costs");
      page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Show annual amounts"))
          .click();
      PlaywrightAssertions.assertThat(
              page.getByRole(
                  AriaRole.LINK, new Page.GetByRoleOptions().setName("Show monthly averages")))
          .isVisible();
      assertThat(page.navigate(comparisonUrl).status()).isEqualTo(200);
      page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("5 booked")).click();
      PlaywrightAssertions.assertThat(
              page.getByText("Spending drill-down", new Page.GetByTextOptions().setExact(false)))
          .isVisible();
      PlaywrightAssertions.assertThat(booked).containsText("Synthetic purchase");

      assertThat(page.url())
          .contains("spendingBucket=ANNUAL_EXTRA", "planId=", "selectedScenario=BASE");
      assertThat(page.navigate(reviewUrl + "?scope=ALL").status()).isEqualTo(200);
      page.setViewportSize(390, 844);
      scopes.getByText("Needs classification 0").click();
      PlaywrightAssertions.assertThat(
              page.getByText("No unclassified transactions for these filters."))
          .isVisible();
      PlaywrightAssertions.assertThat(
              page.getByRole(
                  AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Apply to selected rows")))
          .hasCount(0);
      scopes.getByText("All 1").click();
      assertThat(page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"))
          .isEqualTo(true);
      PlaywrightAssertions.assertThat(booked).containsText("SPENDING");
      page.setViewportSize(1440, 1000);

      openBankAdvanced(page);
      page.locator("#bank-summary-title").click();
      var export = page.waitForDownload(() -> page.getByText("Export totals CSV").click());
      assertThat(Files.readString(export.path())).contains("2025,PLN,-5.00,0,5.00,0,0,true");
      var normalized = page.waitForDownload(() -> page.getByText("Export normalized CSV").click());
      assertThat(Files.readString(normalized.path()))
          .contains("2025,PLN,-5.00000000,0,5.00000000,0,0,true");

      page.locator("#bank-filter-description").fill("not a match");
      page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Filter transactions"))
          .click();
      PlaywrightAssertions.assertThat(booked.locator("tr")).hasCount(0);
      PlaywrightAssertions.assertThat(scopes.getByText("All 0")).isVisible();
      PlaywrightAssertions.assertThat(page.getByText("No transactions match these filters."))
          .isVisible();
      page.locator("#bank-filter-description").fill("synthetic");
      page.locator("#bank-filter-kind").selectOption("SPENDING");
      page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Filter transactions"))
          .click();
      PlaywrightAssertions.assertThat(booked.locator("tr")).hasCount(1);
      page.locator("input[name='selected']").check();
      page.getByText("Adjust normalized totals").click();
      page.locator("input[name='normalizationReason']").fill("One-off synthetic purchase");
      page.getByRole(
              AriaRole.BUTTON,
              new Page.GetByRoleOptions().setName("Exclude from normalized totals"))
          .click();
      PlaywrightAssertions.assertThat(booked).containsText("One-off synthetic purchase");
      PlaywrightAssertions.assertThat(booked).containsText("SPENDING");
      openBankAdvanced(page);
      page.locator("#bank-summary-title").click();
      var factualAfterExclusion =
          page.waitForDownload(() -> page.getByText("Export totals CSV").click());
      assertThat(Files.readString(factualAfterExclusion.path()))
          .contains("2025,PLN,-5.00,0,5.00,0,0,true");
      var normalizedAfterExclusion =
          page.waitForDownload(() -> page.getByText("Export normalized CSV").click());
      assertThat(Files.readString(normalizedAfterExclusion.path()))
          .contains("2025,PLN,0,0,0,0,0,true");

      page.locator("#bank-approvals-title").click();
      page.locator("#bank-incomplete-reason").fill("Only January is covered");
      var approved =
          page.waitForResponse(
              response ->
                  response.url().equals(reviewUrl + "/approve-incomplete")
                      && response.request().method().equals("POST"),
              () ->
                  page.getByText(
                          "Approve as incomplete", new Page.GetByTextOptions().setExact(true))
                      .click());
      assertThat(approved.status()).isEqualTo(302);
      PlaywrightAssertions.assertThat(page.locator("#incomplete-approvals details").first())
          .containsText("Only January is covered");
      page.locator("input[name='selected']").check();
      page.getByText("Adjust normalized totals").click();
      page.getByRole(
              AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Restore to normalized totals"))
          .click();
      PlaywrightAssertions.assertThat(booked).not().containsText("One-off synthetic purchase");
      PlaywrightAssertions.assertThat(page.locator("#incomplete-approvals details").first())
          .containsText("One-off synthetic purchase");
      openBankAdvanced(page);
      var approvals = page.locator("#bank-approvals-title");
      if (approvals.locator("..").getAttribute("open") == null) approvals.click();
      page.getByText("Open the linked Planning year").click();
      PlaywrightAssertions.assertThat(page.getByText("Only January is covered")).isVisible();
      PlaywrightAssertions.assertThat(
              page.getByText(
                  "Provisional booked bank evidence", new Page.GetByTextOptions().setExact(false)))
          .isVisible();
      PlaywrightAssertions.assertThat(
              page.getByText("Rebaseline selected plan with approved spending"))
          .hasCount(0);
    }
  }

  @DisplayName("page Renders Without Browser Errors")
  @ParameterizedTest(name = "{0}")
  @MethodSource("pageCases")
  void pageRendersWithoutBrowserErrors(PageCase pageCase) throws IOException {
    String baseUrl = "http://127.0.0.1:" + port;
    var failures = new ArrayList<String>();
    var writes = new ArrayList<String>();
    BrowserContext context = authenticatedContext();
    context
        .tracing()
        .start(new Tracing.StartOptions().setScreenshots(true).setSnapshots(true).setSources(true));
    Page page = context.newPage();
    page.onPageError(error -> failures.add("page error: " + error));
    page.onConsoleMessage(
        message -> {
          if ("error".equals(message.type()) && pageCase.expectedStatus() < 400)
            failures.add("console error: " + message.text());
        });
    page.onRequestFailed(
        request -> {
          if (request.url().startsWith(baseUrl))
            failures.add("request failed: " + request.method() + " " + request.url());
        });
    page.onRequest(
        request -> {
          if (request.url().startsWith(baseUrl)
              && !Set.of("GET", "HEAD", "OPTIONS").contains(request.method()))
            writes.add(request.method() + " " + request.url());
        });

    boolean passed = false;
    try {
      Response response = page.navigate(baseUrl + pageCase.path());
      assertThat(response).as("navigation response").isNotNull();
      assertThat(response.status())
          .as("HTTP status for %s (%s)", pageCase.name(), pageCase.path())
          .isEqualTo(pageCase.expectedStatus());
      assertThat(page.title()).contains(pageCase.titleText());
      assertThat(page.locator("body").isVisible()).isTrue();
      if (page.locator("main").count() > 0) assertThat(page.locator("main").isVisible()).isTrue();
      assertThat(page.locator("body").textContent())
          .contains(pageCase.headingText())
          .doesNotContain("Whitelabel Error Page", "Internal Server Error", "Exception:");
      assertThat(failures).isEmpty();
      assertThat(writes).as("read-only route navigation").isEmpty();
      passed = true;
    } catch (AssertionError | RuntimeException failure) {
      saveFailureArtifacts(pageCase, page, context);
      throw failure;
    } finally {
      if (passed) context.tracing().stop();
      context.close();
    }
  }

  @DisplayName("primary pages render at narrow viewport without whole-page overflow")
  @Test
  void primaryPagesRenderAtNarrowViewportWithoutOverflow() throws IOException {
    for (Object argument : pageCases().toList()) {
      PageCase pageCase = (PageCase) ((Arguments) argument).get()[0];
      var failures = new ArrayList<String>();
      var writes = new ArrayList<String>();
      try (BrowserContext context = narrowAuthenticatedContext()) {
        Page page = context.newPage();
        page.onPageError(error -> failures.add("page error: " + error));
        page.onConsoleMessage(
            message -> {
              if ("error".equals(message.type()) && pageCase.expectedStatus() < 400)
                failures.add("console error: " + message.text());
            });
        page.onRequest(
            request -> {
              if (request.url().startsWith(baseUrl())
                  && !Set.of("GET", "HEAD", "OPTIONS").contains(request.method()))
                writes.add(request.method() + " " + request.url());
            });
        Response response = page.navigate(baseUrl() + pageCase.path());
        assertThat(response).as("navigation response for %s", pageCase.name()).isNotNull();
        assertThat(response.status()).isEqualTo(pageCase.expectedStatus());
        assertThat(page.locator("body").isVisible()).isTrue();
        assertThat(page.locator("body").textContent()).contains(pageCase.headingText());
        assertThat(
                page.evaluate(
                    "document.documentElement.scrollWidth <= document.documentElement.clientWidth"))
            .as("no whole-page horizontal overflow for %s", pageCase.name())
            .isEqualTo(true);
        assertThat(failures).isEmpty();
        assertThat(writes).as("read-only narrow route navigation").isEmpty();
      }
    }
  }

  @DisplayName("dashboard Period Navigation Loads Selected Period")
  @Test
  void dashboardPeriodNavigationLoadsSelectedPeriod() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/dashboard?");

      var yearToDate =
          page.locator(".iv-period-nav a").filter(new Locator.FilterOptions().setHasText("YTD"));
      yearToDate.click();

      assertThat(page.url()).contains("period=YTD");
      assertThat(yearToDate.getAttribute("aria-current")).isEqualTo("page");
    }
  }

  @DisplayName("shared Navigation Preserves The Cross Page Journey Across Back And Forward")
  @Test
  void sharedNavigationPreservesCrossPageJourneyAcrossBackAndForward() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/dashboard?");

      clickNavigation(page, "Long-term assets");
      assertThat(page.url()).contains("/long-term-assets");
      clickNavigation(page, "Profile");
      assertThat(page.url()).contains("/investment-profile");
      clickNavigation(page, "Simulation");
      assertThat(page.url()).contains("/simulation");

      page.goBack();
      assertThat(page.url()).contains("/investment-profile");
      page.goBack();
      assertThat(page.url()).contains("/long-term-assets");
      page.goForward();
      assertThat(page.url()).contains("/investment-profile");
      page.goForward();
      assertThat(page.url()).contains("/simulation");
    }
  }

  private static void clickNavigation(Page page, String name) {
    page.waitForNavigation(
        () ->
            page.getByRole(
                    com.microsoft.playwright.options.AriaRole.LINK,
                    new Page.GetByRoleOptions().setName(name).setExact(true))
                .click());
  }

  @DisplayName("asset Detail Period Navigation Loads Selected Period")
  @Test
  void assetDetailPeriodNavigationLoadsSelectedPeriod() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/dashboard/assets/AAPL.US?");

      page.getByRole(
              com.microsoft.playwright.options.AriaRole.LINK,
              new Page.GetByRoleOptions().setName("YTD"))
          .click();

      assertThat(page.url()).contains("period=YTD");
      assertThat(
              page.getByRole(
                      com.microsoft.playwright.options.AriaRole.LINK,
                      new Page.GetByRoleOptions().setName("YTD"))
                  .getAttribute("aria-current"))
          .isEqualTo("page");
    }
  }

  @DisplayName("long Term Asset Category Can Be Expanded")
  @Test
  void longTermAssetCategoryCanBeExpanded() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/long-term-assets?");

      var details = page.locator("#real-estate .iv-planning-section__details");
      page.locator("#real-estate .iv-planning-section__header").click();

      assertThat(details.getAttribute("open")).isNotNull();
      assertThat(details.locator("tbody").isVisible()).isTrue();
    }
  }

  @DisplayName("long Term Summary Shows Other Allocation And Cash Economics")
  @Test
  void longTermSummaryShowsOtherAllocationAndCashEconomics() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/long-term-assets?");

      var personal = page.locator("#personal-assets");
      assertThat(
              personal
                  .getByText("Personal assets", new Locator.GetByTextOptions().setExact(true))
                  .count())
          .isPositive();
      assertThat(
              personal
                  .getByText("Family Car", new Locator.GetByTextOptions().setExact(true))
                  .count())
          .isPositive();
      assertThat(page.locator(".iv-long-term-allocation__legend").textContent())
          .contains("Personal assets");

      page.locator("#cash-reserves .iv-planning-section__header").click();
      assertThat(page.locator("#cash-reserves").textContent()).contains("Cash reserve");
    }
  }

  @DisplayName("investment Profile Shows Module Owned Summary Semantics")
  @Test
  void investmentProfileShowsModuleOwnedSummarySemantics() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/investment-profile?");

      String header = page.locator(".iv-planning-topbar").textContent();
      assertThat(header)
          .contains("Net worth", "Annual Income / year planned · 2026", "Annual cost / year")
          .doesNotContain("Market return");

      Locator sourceCards = page.locator(".iv-profile-source-card");
      assertThat(sourceCards.count()).isEqualTo(2);
      String marketCard = sourceCards.nth(0).textContent();
      String longTermCard = sourceCards.nth(1).textContent();
      assertThat(marketCard)
          .contains("Income YTD", "Annual income:", "Annualized return (net)")
          .doesNotContain("p.a.");
      assertThat(
              sourceCards
                  .nth(0)
                  .locator(".iv-profile-source-card__metrics > div")
                  .nth(2)
                  .locator("strong")
                  .textContent())
          .matches("-?\\d+\\.\\d%|Unavailable");
      assertThat(longTermCard).contains("Income YTD").doesNotContain("Basis");

      String allocation = page.locator(".iv-profile-allocation").textContent();
      assertThat(allocation)
          .contains("Short-term assets", "Long-term assets", "Asset type")
          .containsAnyOf("Short-term asset", "Long-term asset")
          .containsAnyOf("Cash · Long-term asset", "Other · Long-term asset")
          .doesNotContain("Liquid", "Illiquid");

      String sourceLongTermPercentage = percentageIn(longTermCard);
      String allocationLongTermPercentage = percentageAfter(allocation, "Long-term assets ");
      // The source card uses the investment base; allocation also includes personal assets.
      assertThat(sourceLongTermPercentage).isNotEqualTo(allocationLongTermPercentage);
    }
  }

  private static String percentageIn(String text) {
    var matcher = Pattern.compile("(-?\\d+\\.\\d%)").matcher(text);
    assertThat(matcher.find()).isTrue();
    return matcher.group(1);
  }

  private static String percentageAfter(String text, String prefix) {
    var matcher = Pattern.compile(Pattern.quote(prefix) + "(-?\\d+\\.\\d%)").matcher(text);
    assertThat(matcher.find()).isTrue();
    return matcher.group(1);
  }

  @DisplayName("real Estate Contract Edit Can Be Opened And Cancelled")
  @Test
  void realEstateContractEditCanBeOpenedAndCancelled() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/long-term-assets/9402/real-estate?");

      page.locator("[data-edit-contract]").click();
      assertThat(page.locator("[data-contract-edit]").isVisible()).isTrue();

      page.locator("[data-cancel-edit]").click();
      assertThat(page.locator("[data-contract-read]").isVisible()).isTrue();
    }
  }

  @DisplayName("simulation Year Control Changes Visible Snapshot")
  @Test
  void simulationYearControlChangesVisibleSnapshot() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/simulation?&planId=9201");
      String initialYear = page.locator("#plan-year-selector").inputValue();

      page.locator("[data-plan-next]").click();

      assertThat(page.locator("#plan-year-selector").inputValue()).isNotEqualTo(initialYear);
      assertThat(page.locator("[data-plan-snapshot]:visible").count()).isEqualTo(1);
    }
  }

  @DisplayName("plan Editor Shows Invalid Retirement Age")
  @Test
  void planEditorShowsInvalidRetirementAge() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/simulation/plan/edit?&planId=9201");

      page.locator("#retirement-age").fill("90");

      assertThat(page.locator("[data-plan-error='retirementAge']").textContent())
          .contains("cannot be after plan exit age");
    }
  }

  @DisplayName("retirement Analysis Tabs Switch Panels")
  @Test
  void retirementAnalysisTabsSwitchPanels() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/analysis?&planId=9201");

      page.locator("[data-analysis-tab='risk']").click();

      assertThat(page.locator("#analysis-panel-risk").isVisible()).isTrue();
      assertThat(page.locator("[data-analysis-tab='risk']").getAttribute("aria-selected"))
          .isEqualTo("true");
    }
  }

  @DisplayName("settings Page Uses Shared Navigation And Provider Forms")
  @Test
  void settingsPageUsesSharedNavigationAndProviderForms() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/settings/integrations");

      assertThat(
              page.locator(".iv-page-nav")
                  .getByText("Settings", new Locator.GetByTextOptions().setExact(true))
                  .count())
          .isPositive();
      assertThat(page.locator(".iv-settings-card").count()).isGreaterThan(0);
      assertThat(page.locator(".iv-settings-card").first().locator("button[type='submit']").count())
          .isPositive();
      assertThat(page.locator("body").textContent()).doesNotContain("apiKey");
    }
  }

  @DisplayName("integration Settings Configure Control Reveals Provider Form")
  @Test
  void integrationSettingsConfigureControlRevealsProviderForm() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/settings/integrations");

      Locator provider = page.locator(".iv-settings-card").first();
      Locator configure = provider.locator("details.iv-settings-details > summary");
      Locator form = provider.locator("form.iv-settings-form");

      assertThat(configure.isVisible()).isTrue();
      assertThat(form.isVisible()).isFalse();
      configure.click();

      assertThat(provider.locator("details.iv-settings-details").getAttribute("open")).isNotNull();
      assertThat(form.isVisible()).isTrue();
      assertThat(
              form.getByRole(
                      com.microsoft.playwright.options.AriaRole.BUTTON,
                      new Locator.GetByRoleOptions().setName("Save changes").setExact(true))
                  .isEnabled())
          .isTrue();
    }
  }

  @DisplayName("investment Profile Shows Income Summary")
  @Test
  void investmentProfileShowsIncomeSummary() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/investment-profile?");

      Locator sourceCards = page.locator(".iv-profile-source-card");
      assertThat(sourceCards.count()).isEqualTo(2);
      assertThat(sourceCards.nth(0).isVisible()).isTrue();
      assertThat(sourceCards.nth(0).textContent())
          .contains(
              "Market investments", "Annual income:", "Annualized return (net)", "Income YTD");
      assertThat(sourceCards.nth(1).isVisible()).isTrue();
      assertThat(sourceCards.nth(1).textContent())
          .contains("Long-term assets", "Annual income:", "Annualized return (net)", "Income YTD");
    }
  }

  @DisplayName("reconciliation Shared Navigation Opens Profile")
  @Test
  void reconciliationSharedNavigationOpensProfile() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/dashboard/reconciliation?");

      Locator profile =
          page.locator(".iv-page-nav")
              .getByText("Profile", new Locator.GetByTextOptions().setExact(true));
      assertThat(profile.isVisible()).isTrue();
      profile.click();

      assertThat(page.url()).contains("/portfolios/2/investment-profile");
      assertThat(page.locator("#sources-title").textContent()).isEqualTo("Income sources");
    }
  }

  @DisplayName("long Term Asset Dates Use Readable Display Format")
  @Test
  void longTermAssetDatesUseReadableDisplayFormat() {
    try (BrowserContext context = authenticatedContext()) {
      Page page = context.newPage();
      page.navigate(baseUrl() + "/portfolios/2/long-term-assets/9402/real-estate?");

      assertThat(page.locator(".iv-rental-contract__date").first().textContent())
          .containsPattern("\\b\\d{1,2} [A-Z][a-z]{2} \\d{4}\\b")
          .doesNotContain("2026-");
    }
  }

  Stream<Arguments> pageCases() {
    int currentYear = Year.now(applicationClock).getValue();
    return Stream.of(
            new PageCase("home", "/", 200, "Investory", "Welcome to Investory"),
            new PageCase(
                "dashboard", "/portfolios/2/dashboard?", 200, "Investory", "Portfolio structure"),
            new PageCase(
                "asset detail",
                "/portfolios/2/dashboard/assets/AAPL.US?",
                200,
                "AAPL.US",
                "AAPL.US"),
            new PageCase(
                "asset not found",
                "/portfolios/2/dashboard/assets/UI-NOT-FOUND?",
                404,
                "Asset not found",
                "Asset not found"),
            new PageCase(
                "reconciliation",
                "/portfolios/2/dashboard/reconciliation?",
                200,
                "Reconciliation",
                "Reconciliation"),
            new PageCase(
                "long-term assets",
                "/portfolios/2/long-term-assets?",
                200,
                "Long-term assets",
                "Long-term assets"),
            new PageCase(
                "new bond", "/portfolios/2/long-term-assets/new/bond?", 200, "Bond", "Add bond"),
            new PageCase(
                "new cash reserve",
                "/portfolios/2/long-term-assets/new/cash-reserve?",
                200,
                "Cash reserve",
                "Add cash reserve"),
            new PageCase(
                "new real estate",
                "/portfolios/2/long-term-assets/new/real-estate?",
                200,
                "Real estate",
                "Add real estate"),
            new PageCase(
                "new personal asset",
                "/portfolios/2/long-term-assets/new/personal-asset?",
                200,
                "Personal asset",
                "Add personal asset"),
            new PageCase(
                "cash reserve detail",
                "/portfolios/2/long-term-assets/9401/cash-reserve?",
                200,
                "Cash reserve",
                "Edit cash reserve"),
            new PageCase(
                "bond detail",
                "/portfolios/2/long-term-assets/9405/bond?",
                200,
                "Bond",
                "Edit bond"),
            new PageCase(
                "interest-bearing cash reserve detail",
                "/portfolios/2/long-term-assets/9406/cash-reserve?",
                200,
                "Cash reserve",
                "Edit cash reserve"),
            new PageCase(
                "personal asset detail",
                "/portfolios/2/long-term-assets/9404/personal-asset?",
                200,
                "Personal asset",
                "Edit personal asset"),
            new PageCase(
                "apartment A detail",
                "/portfolios/2/long-term-assets/9402/real-estate?",
                200,
                "Apartment A",
                "Apartment A"),
            new PageCase(
                "investment profile",
                "/portfolios/2/investment-profile?",
                200,
                "Profile",
                "Income sources"),
            new PageCase(
                "simulation",
                "/portfolios/2/simulation?&planId=9201",
                200,
                "Retirement simulation",
                "Plan timeline"),
            new PageCase(
                "retirement sandbox",
                "/portfolios/2/simulation/sandbox",
                200,
                "Retirement sandbox",
                "NOK — spending is not fully funded"),
            new PageCase(
                "plan editor",
                "/portfolios/2/simulation/plan/edit?&planId=9201",
                200,
                "Edit plan",
                "Edit plan"),
            new PageCase(
                "retirement analysis",
                "/portfolios/2/analysis?&planId=9201",
                200,
                "Retirement analysis",
                "Economic risks"),
            new PageCase(
                "live year review",
                "/portfolios/2/simulation/timeline/" + currentYear + "?&planId=9201",
                200,
                "Live year review",
                "Live Year Review"),
            new PageCase(
                "past year review",
                "/portfolios/2/simulation/timeline/2025?&planId=9201",
                200,
                "Year review",
                "2025 Year review"),
            new PageCase(
                "integration settings",
                "/settings/integrations",
                200,
                "Integration settings",
                "Integration settings"))
        .map(Arguments::of);
  }

  private void saveFailureArtifacts(PageCase pageCase, Page page, BrowserContext context)
      throws IOException {
    Files.createDirectories(ARTIFACT_DIRECTORY);
    String name = pageCase.name().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
    page.screenshot(
        new Page.ScreenshotOptions()
            .setPath(ARTIFACT_DIRECTORY.resolve(name + ".png"))
            .setFullPage(true));
    Files.writeString(ARTIFACT_DIRECTORY.resolve(name + ".html"), page.content());
    context
        .tracing()
        .stop(new Tracing.StopOptions().setPath(ARTIFACT_DIRECTORY.resolve(name + "-trace.zip")));
  }

  private BrowserContext authenticatedContext() {
    BrowserContext context =
        browser.newContext(
            new Browser.NewContextOptions()
                .setHttpCredentials("admin", "change-me-admin")
                .setViewportSize(1440, 1000));
    context.setDefaultTimeout(Duration.ofMinutes(2).toMillis());
    context.setDefaultNavigationTimeout(Duration.ofMinutes(2).toMillis());
    return context;
  }

  private BrowserContext narrowAuthenticatedContext() {
    BrowserContext context =
        browser.newContext(
            new Browser.NewContextOptions()
                .setHttpCredentials("admin", "change-me-admin")
                .setViewportSize(390, 844));
    context.setDefaultTimeout(Duration.ofMinutes(2).toMillis());
    context.setDefaultNavigationTimeout(Duration.ofMinutes(2).toMillis());
    return context;
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + port;
  }

  private record PageCase(
      String name, String path, int expectedStatus, String titleText, String headingText) {}
}
