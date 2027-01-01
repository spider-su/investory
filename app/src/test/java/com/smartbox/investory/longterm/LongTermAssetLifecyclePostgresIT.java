package com.smartbox.investory.longterm;

import static org.assertj.core.api.Assertions.assertThat;

import com.smartbox.investory.longterm.api.LongTermAssetAnnualSnapshotReader;
import com.smartbox.investory.longterm.api.LongTermAssetProfileReader;
import com.smartbox.investory.longterm.api.LongTermAssetsApi;
import com.smartbox.investory.longterm.api.model.CashFlowType;
import com.smartbox.investory.longterm.api.model.Frequency;
import com.smartbox.investory.longterm.api.model.RealEstateCommand;
import com.smartbox.investory.longterm.api.model.RentalContractCommand;
import com.smartbox.investory.longterm.api.model.RentalContractStatusModel;
import com.smartbox.investory.longterm.api.model.RentalTermCommand;
import com.smartbox.investory.longterm.api.model.UpdateRentalContractCommand;
import com.smartbox.investory.longterm.infrastructure.bond.BondRepository;
import com.smartbox.investory.shared.assets.AssetEconomicCategory;
import com.smartbox.investory.shared.currency.CurrencyType;
import com.smartbox.investory.testsupport.FastDatabaseTest;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** Proves the Long-Term command, JPA, PostgreSQL, economics, and read-model lifecycle. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = "investory.time.fixed-instant=2026-09-07T12:00:00Z")
@Transactional
class LongTermAssetLifecyclePostgresIT extends FastDatabaseTest {
  private static final Long PORTFOLIO_ID = 7_000_001L;

  @Autowired private LongTermAssetsApi assets;
  @Autowired private LongTermAssetProfileReader profiles;
  @Autowired private LongTermAssetAnnualSnapshotReader annualSnapshots;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private EntityManager entityManager;
  @Autowired private BondRepository bonds;

  @Autowired
  private com.smartbox.investory.longterm.application.service.BondReinvestmentService reinvestments;

  @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;

  @Test
  @org.springframework.transaction.annotation.Transactional(
      propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  void concurrentConfirmationDebitsOnceAndPreservesEarlierBalances() throws Exception {
    long portfolio = 7000003L;
    jdbc.update(
        "insert into portfolios(id,name,base_currency,local_currency,user_id) values (?, 'Ladder IT', 'USD','USD',1)",
        portfolio);
    try {
      long id =
          jdbc.queryForObject(
              "insert into bond(portfolio_id,name,currency,value,interest_rate,maturity_date) values (?, 'Ladder', 'USD',100,0.04,'2026-09-01') returning id",
              Long.class,
              portfolio);
      jdbc.update(
          "insert into cash_reserve(portfolio_id,name,currency,value) values (?, 'Cash', 'USD', 25), (?, 'Other', 'PLN', 100)",
          portfolio,
          portfolio);
      var maturity = LocalDate.of(2028, 1, 1);
      reinvestments.save(portfolio, id, new BigDecimal("130"), new BigDecimal("0.05"), maturity);
      org.junit.jupiter.api.Assertions.assertThrows(
          IllegalArgumentException.class, () -> reinvestments.confirm(portfolio, id));
      org.junit.jupiter.api.Assertions.assertThrows(
          java.util.NoSuchElementException.class, () -> reinvestments.confirm(portfolio + 1, id));
      reinvestments.save(portfolio, id, new BigDecimal("120"), new BigDecimal("0.05"), maturity);
      var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
      tx.executeWithoutResult(
          status -> {
            reinvestments.confirm(portfolio, id);
            entityManager.flush();
            status.setRollbackOnly();
          });
      assertThat(
              jdbc.queryForObject(
                  "select value from cash_reserve where portfolio_id=? and currency='USD'",
                  BigDecimal.class,
                  portfolio))
          .isEqualByComparingTo("25");
      assertThat(
              jdbc.queryForObject(
                  "select count(*) from bond where portfolio_id=? and archived_at is null",
                  Integer.class,
                  portfolio))
          .isOne();
      assertThat(reinvestments.sources(portfolio).getFirst().draft()).isNotNull();
      var start = new java.util.concurrent.CyclicBarrier(2);
      try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
        java.util.concurrent.Callable<Void> confirm =
            () -> {
              start.await(10, java.util.concurrent.TimeUnit.SECONDS);
              reinvestments.confirm(portfolio, id);
              return null;
            };
        var first = pool.submit(confirm);
        var second = pool.submit(confirm);
        first.get(20, java.util.concurrent.TimeUnit.SECONDS);
        second.get(20, java.util.concurrent.TimeUnit.SECONDS);
      }
      assertThat(
              jdbc.queryForObject(
                  "select value from cash_reserve where portfolio_id=? and currency='USD'",
                  BigDecimal.class,
                  portfolio))
          .isEqualByComparingTo("5");
      assertThat(
              jdbc.queryForObject(
                  "select count(*) from bond where portfolio_id=?", Integer.class, portfolio))
          .isEqualTo(2);
      jdbc.update("delete from cash_reserve where portfolio_id=? and currency='PLN'", portfolio);
      for (var date : List.of(LocalDate.of(2026, 9, 6), LocalDate.of(2026, 9, 7))) {
        var rows = profiles.snapshot(portfolio, date).projectionInputs();
        assertThat(
                rows.stream()
                    .filter(a -> a.name().equals("Ladder"))
                    .findFirst()
                    .orElseThrow()
                    .currentValue())
            .isEqualByComparingTo(date.getDayOfMonth() == 6 ? "100" : "120");
        assertThat(
                rows.stream()
                    .filter(a -> a.name().equals("Cash"))
                    .findFirst()
                    .orElseThrow()
                    .currentValue())
            .isEqualByComparingTo(date.getDayOfMonth() == 6 ? "25" : "5");
      }
    } finally {
      jdbc.update(
          "delete from bond_reinvestment_cash where source_bond_id in (select id from bond where portfolio_id=?)",
          portfolio);
      jdbc.update(
          "delete from bond_reinvestment_draft where source_bond_id in (select id from bond where portfolio_id=?)",
          portfolio);
      jdbc.update("delete from bond where portfolio_id=?", portfolio);
      jdbc.update("delete from cash_reserve where portfolio_id=?", portfolio);
      jdbc.update("delete from portfolios where id=?", portfolio);
    }
  }

  @Test
  void draftDoesNotChangeHoldingsAndConfirmationIsScopedAndIdempotent() {
    jdbc.update(
        "insert into portfolios(id, name, base_currency, local_currency, user_id) values (?, ?, 'USD', 'USD', 1)",
        PORTFOLIO_ID,
        "Reinvestment test");
    var bond = new com.smartbox.investory.longterm.infrastructure.bond.BondEntity();
    bond.setPortfolioId(PORTFOLIO_ID);
    bond.setName("Matured");
    bond.setCurrency(CurrencyType.USD);
    bond.setValue(new BigDecimal("100"));
    bond.setInterestRate(new BigDecimal("0.04"));
    bond.setMaturityDate(LocalDate.of(2026, 9, 1));
    bonds.saveAndFlush(bond);
    reinvestments.save(
        PORTFOLIO_ID,
        bond.getId(),
        new BigDecimal("80"),
        new BigDecimal("0.05"),
        LocalDate.of(2028, 1, 1));
    assertThat(bond.getValue()).isEqualByComparingTo("100");

    reinvestments.confirm(PORTFOLIO_ID, bond.getId());
    reinvestments.confirm(PORTFOLIO_ID, bond.getId());
    entityManager.flush();
    assertThat(
            jdbc.queryForObject(
                "select sum(value) from cash_reserve where portfolio_id=? and currency='USD'",
                BigDecimal.class,
                PORTFOLIO_ID))
        .isEqualByComparingTo("20");
    assertThat(bond.getArchivedAt()).isEqualTo(LocalDate.of(2026, 9, 7));
    assertThat(bonds.findAllByPortfolioIdAndArchivedAtIsNullOrderByName(PORTFOLIO_ID)).hasSize(1);
  }

  @Test
  void realEstateAndRentalContractLifecycleRoundTripsThroughPostgres() {
    jdbc.update(
        "insert into portfolios(id, name, base_currency, local_currency, user_id) values (?, ?, 'USD', 'USD', 1)",
        PORTFOLIO_ID,
        "Long-Term lifecycle test");
    var estate =
        assets.createRealEstate(
            new RealEstateCommand(
                PORTFOLIO_ID,
                null,
                "Lifecycle rental",
                CurrencyType.USD,
                new BigDecimal("300000"),
                new BigDecimal("12000"),
                LocalDate.of(2025, 1, 1),
                "LT-LIFECYCLE-1",
                "PostgreSQL lifecycle test"));

    var first =
        assets.createRentalContract(
            new RentalContractCommand(
                PORTFOLIO_ID,
                estate.id(),
                "First tenant",
                "first@example.com",
                "+48 100 200 300",
                LocalDate.of(2025, 1, 1),
                null,
                false,
                terms("2000", "1200", "300")));
    var updated =
        assets.updateRentalContract(
            new UpdateRentalContractCommand(
                PORTFOLIO_ID,
                estate.id(),
                first.id(),
                "Updated tenant",
                "updated@example.com",
                "+48 300 200 100",
                LocalDate.of(2025, 1, 1),
                null,
                terms("2200", "2400", "300")));

    assertThat(updated.id()).isEqualTo(first.id());
    var current2025 = assets.realEstateSummary(PORTFOLIO_ID, estate.id(), LocalDate.of(2025, 6, 1));
    assertThat(current2025.monthlyRentalIncome()).isEqualByComparingTo("2200");
    assertThat(current2025.annualEconomics().netAnnualIncomeAfterTax())
        .isEqualByComparingTo("11760");

    var successor =
        assets.createRentalContract(
            new RentalContractCommand(
                PORTFOLIO_ID,
                estate.id(),
                "Successor tenant",
                null,
                null,
                LocalDate.of(2026, 1, 1),
                null,
                true,
                List.of(term(CashFlowType.RENT, "2500", Frequency.MONTHLY, false))));

    assertThat(assets.rentalContracts(PORTFOLIO_ID, estate.id(), LocalDate.of(2026, 6, 1)))
        .extracting(contract -> contract.id())
        .containsExactly(successor.id(), first.id());
    assertThat(
            assets.rentalContracts(PORTFOLIO_ID, estate.id(), LocalDate.of(2026, 6, 1)).stream()
                .filter(contract -> contract.id().equals(first.id()))
                .findFirst()
                .orElseThrow()
                .endDate())
        .isEqualTo(LocalDate.of(2025, 12, 31));

    var profile = profiles.snapshot(PORTFOLIO_ID, LocalDate.of(2026, 6, 1));
    assertThat(profile.assets())
        .filteredOn(asset -> asset.category() == AssetEconomicCategory.REAL_ESTATE)
        .singleElement()
        .satisfies(
            asset -> {
              assertThat(asset.currentValue()).isEqualByComparingTo("300000");
              assertThat(asset.currency()).isEqualTo(CurrencyType.USD);
            });
    assertThat(profile.projectionInputs())
        .filteredOn(input -> input.id().equals(estate.id()))
        .singleElement()
        .satisfies(input -> assertThat(input.rentalContracts()).hasSize(2));

    var historical = annualSnapshots.historicalAnnualSnapshot(PORTFOLIO_ID, 2025);
    assertThat(historical.rentalIncome()).isEqualByComparingTo("11760");
    assertThat(historical.realEstateValue()).isNull();

    assets.terminateRentalContract(
        PORTFOLIO_ID, estate.id(), successor.id(), LocalDate.of(2026, 9, 7));
    assertThat(assets.rentalContracts(PORTFOLIO_ID, estate.id(), LocalDate.of(2026, 9, 8)))
        .filteredOn(contract -> contract.id().equals(successor.id()))
        .singleElement()
        .satisfies(
            contract -> {
              assertThat(contract.status()).isEqualTo(RentalContractStatusModel.TERMINATED);
              assertThat(contract.terminatedDate()).isEqualTo(LocalDate.of(2026, 9, 7));
              assertThat(contract.effectiveEndDate()).isEqualTo(LocalDate.of(2026, 9, 7));
            });

    entityManager.flush();
    assertPersistedContractFacts(estate.id(), first.id(), successor.id());
    assertSharedAssetIdentity(estate.id());

    assets.archive(PORTFOLIO_ID, estate.id());
    entityManager.flush();
    assertThat(
            assets.overview(PORTFOLIO_ID, LocalDate.of(2026, 9, 7)).groups().stream()
                .flatMap(group -> group.assets().stream()))
        .noneMatch(asset -> asset.id().equals(estate.id()));
    assertThat(assets.archived(PORTFOLIO_ID, LocalDate.of(2026, 9, 7)))
        .extracting(asset -> asset.id())
        .contains(estate.id());
    assertThat(
            jdbc.queryForObject(
                "select archived_at from real_estate where id = ?", LocalDate.class, estate.id()))
        .isEqualTo(LocalDate.of(2026, 9, 7));

    assets.reactivate(PORTFOLIO_ID, estate.id());
    entityManager.flush();
    assertThat(
            assets.overview(PORTFOLIO_ID, LocalDate.of(2026, 9, 7)).groups().stream()
                .flatMap(group -> group.assets().stream()))
        .anyMatch(asset -> asset.id().equals(estate.id()));
    assertThat(
            jdbc.queryForObject(
                "select archived_at is null from real_estate where id = ?",
                Boolean.class,
                estate.id()))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                "select count(*) from long_term_asset_archive_interval where asset_id = ? and archived_from = date '2026-09-07' and archived_to = date '2026-09-07'",
                Integer.class,
                estate.id()))
        .isOne();
  }

  @Test
  void weightedReturnBondProjectionFiltersPortfolioArchiveAndAcquisitionDate() {
    jdbc.update(
        "insert into portfolios(id, name, base_currency, local_currency, user_id) values (?, ?, 'USD', 'USD', 1)",
        PORTFOLIO_ID,
        "Bond projection test");
    jdbc.update(
        "insert into investory.bond(portfolio_id, name, currency, value, acquisition_date, interest_rate, maturity_date) values (?, ?, 'USD', 100, ?, 0.05, ?), (?, ?, 'USD', 200, ?, 0.06, ?), (?, ?, 'USD', 300, ?, 0.07, ?)",
        PORTFOLIO_ID,
        "boundary",
        LocalDate.of(2026, 9, 6),
        LocalDate.of(2027, 9, 6),
        PORTFOLIO_ID,
        "future",
        LocalDate.of(2026, 9, 7),
        LocalDate.of(2027, 9, 7),
        PORTFOLIO_ID,
        "archived",
        LocalDate.of(2026, 9, 6),
        LocalDate.of(2027, 9, 6));
    jdbc.update(
        "update investory.bond set archived_at = ? where portfolio_id = ? and name = ?",
        LocalDate.of(2026, 9, 5),
        PORTFOLIO_ID,
        "archived");

    var rows = bonds.findWeightedReturnBonds(PORTFOLIO_ID, LocalDate.of(2026, 9, 6));

    assertThat(rows).hasSize(1);
    assertThat(rows.getFirst().getValue()).isEqualByComparingTo("100");
    assertThat(rows.getFirst().getInterestRate()).isEqualByComparingTo("0.05");
  }

  private void assertPersistedContractFacts(Long assetId, Long firstId, Long successorId) {
    assertThat(
            jdbc.queryForObject(
                "select count(*) from rental_contract where real_estate_id = ?",
                Integer.class,
                assetId))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "select end_date from rental_contract where id = ?", LocalDate.class, firstId))
        .isEqualTo(LocalDate.of(2025, 12, 31));
    assertThat(
            jdbc.queryForObject(
                "select terminated_date from rental_contract where id = ?",
                LocalDate.class,
                successorId))
        .isEqualTo(LocalDate.of(2026, 9, 7));
    assertThat(
            jdbc.queryForObject(
                "select amount from rental_contract_term where rental_contract_id = ? and cash_flow_type = 'RENT'",
                BigDecimal.class,
                firstId))
        .isEqualByComparingTo("2200");
  }

  private void assertSharedAssetIdentity(Long assetId) {
    assertThat(
            jdbc.queryForObject(
                "select (select count(*) from real_estate where id = ?) + (select count(*) from bond where id = ?) + (select count(*) from cash_reserve where id = ?) + (select count(*) from personal_asset where id = ?)",
                Integer.class,
                assetId,
                assetId,
                assetId,
                assetId))
        .isOne();
    assertThat(
            jdbc.queryForObject(
                "select complete from long_term_asset_history where asset_id = ?",
                Boolean.class,
                assetId))
        .isTrue();
  }

  private static List<RentalTermCommand> terms(
      String rent, String insurance, String tenantUtilities) {
    return List.of(
        term(CashFlowType.RENT, rent, Frequency.MONTHLY, false),
        term(CashFlowType.INSURANCE, insurance, Frequency.ANNUAL, false),
        term(CashFlowType.UTILITIES, tenantUtilities, Frequency.MONTHLY, true));
  }

  private static RentalTermCommand term(
      CashFlowType type, String amount, Frequency frequency, boolean paidByTenant) {
    return new RentalTermCommand(type, new BigDecimal(amount), frequency, paidByTenant);
  }
}
