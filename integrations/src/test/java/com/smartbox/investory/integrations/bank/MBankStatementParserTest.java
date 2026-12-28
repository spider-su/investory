package com.smartbox.investory.integrations.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class MBankStatementParserTest {

  private static final String STRUCTURED =
      """
      #mBank;Historia operacji
      #Za okres:
      2026-01-01;2026-01-31
      #Na rachunku:
      PL00 0000 0000 0000 0000 0000 0000
      #Waluta:
      PLN
      #Saldo pocz\u0105tkowe:
      100,00 PLN

      #Data ksi\u0119gowania;#Data operacji;#Opis operacji;#Tytu\u0142;#Nadawca/Odbiorca;#Numer konta;#Kwota;#Saldo po operacji
      2026-01-03;2026-01-02;Zakup;"Tytu\u0142; ""\u0141\u00f3d\u017a""\";"Sklep \u0141\u00f3d\u017a";PL00 0000 0000 0000 0000 0000 0001;-10,00 PLN;90,00 PLN
      2026-01-03;2026-01-02;Anulowanie;Zwrot;Sklep;00000000000000000000000001;10,00;100,00 PLN
      2026-01-03;2026-01-02;Zakup;"Tytu\u0142; ""\u0141\u00f3d\u017a""\";"Sklep \u0141\u00f3d\u017a";PL00 0000 0000 0000 0000 0000 0001;-10,00 PLN;90,00 PLN

      ;;;;#Podsumowanie;Uznania;Obci\u0105\u017cenia;\u0141\u0105cznie
      ;;;;#Liczba operacji;1;2;3
      ;;;;#Suma operacji;10,00 PLN;-20,00 PLN;-10,00 PLN
      ;;;;#Saldo ko\u0144cowe;;;90,00 PLN
      "Dokument wygenerowany elektronicznie; nie wymaga podpisu."
      """;

  @Test
  void parsesStructuredCp1250CrLfExportWithDeclaredCoverageAndSeparateFields() {
    var statement = new MBankStatementParser().parse(cp1250(STRUCTURED.replace("\n", "\r\n")));
    assertThat(statement.account()).isEqualTo("00000000000000000000000000");
    assertThat(statement.from()).isEqualTo(LocalDate.of(2026, 1, 1));
    assertThat(statement.through()).isEqualTo(LocalDate.of(2026, 1, 31));
    assertThat(statement.currency()).isEqualTo("PLN");
    assertThat(statement.closingBalance()).isEqualByComparingTo("90.00");
    assertThat(statement.transactions()).hasSize(3);
    assertThat(statement.transactions().getFirst()).isEqualTo(statement.transactions().getLast());
    var transaction = statement.transactions().getFirst();
    assertThat(transaction.description()).isEqualTo("Zakup");
    assertThat(transaction.title()).isEqualTo("Tytu\u0142; \"\u0141\u00f3d\u017a\"");
    assertThat(transaction.counterpartyName()).isEqualTo("Sklep \u0141\u00f3d\u017a");
    assertThat(transaction.counterpartyAccount()).isEqualTo("00000000000000000000000001");
    assertThat(transaction.bookingDate()).isEqualTo(LocalDate.of(2026, 1, 3));
    assertThat(transaction.operationDate()).isEqualTo(LocalDate.of(2026, 1, 2));
  }

  @Test
  void canonicalizesApostropheWrappedAccountsWithoutChangingCounterpartyEvidence() {
    var rawCounterparty = " 'pl00 0000 0000 0000 0000 0000 0001' ";
    var source =
        STRUCTURED
            .replace("PL00 0000 0000 0000 0000 0000 0000", "'PL00 0000 0000 0000 0000 0000 0000'")
            .replace("PL00 0000 0000 0000 0000 0000 0001", rawCounterparty);

    var statement = new MBankStatementParser().parse(cp1250(source));

    assertThat(statement.account()).isEqualTo("00000000000000000000000000");
    assertThat(statement.transactions().getFirst().counterpartyAccount())
        .isEqualTo("00000000000000000000000001");
    assertThat(statement.transactions().getFirst().rawCounterpartyAccount())
        .isEqualTo(rawCounterparty);
  }

  @Test
  void canonicalizesSpreadsheetPrefixedAccountsButKeepsNonAccountText() {
    assertThat(MBankStatementParser.counterpartyAccount("'DE00 0000 0000 0000 0000 00"))
        .isEqualTo("DE00000000000000000000");
    assertThat(MBankStatementParser.counterpartyAccount("  'not'an account'  "))
        .isEqualTo("'not'an account'");
  }

  @Test
  void rejectsBookingOutsideDeclaredPeriodEvenWhenBalancesReconcile() {
    assertThatThrownBy(
            () ->
                new MBankStatementParser()
                    .parse(cp1250(STRUCTURED.replace("2026-01-01;", "2026-01-04;"))))
        .hasMessageContaining("booking date outside the declared statement period");
  }

  @Test
  void readsACompactDateRangeAndAnUncaptionedPositionedSummary() {
    var source =
        STRUCTURED
            .replace("2026-01-01;2026-01-31", "od 2026-01-01 do 2026-01-31")
            .replace("#Podsumowanie;", ";")
            .replace(";1;2;3\n", ";1;2;3;\n")
            .replace("PL00 0000 0000 0000 0000 0000 0001", "DE00 0000 0000 0000 0000 00");

    var statement = new MBankStatementParser().parse(cp1250(source));
    assertThat(statement.from()).isEqualTo(LocalDate.of(2026, 1, 1));
    assertThat(statement.through()).isEqualTo(LocalDate.of(2026, 1, 31));
    assertThat(statement.transactions().getFirst().counterpartyAccount())
        .isEqualTo("DE00000000000000000000");
  }

  @Test
  void reconcilesAPreBookingSummaryWithDebitMagnitudesAndDottedCoverageDates() {
    var source =
        """
        #Za okres:;
        01.02.2027;28.02.2027;
        #Waluta:;
        PLN;
        #Numer rachunku:;
        00000000000000000000000000;

        #Rodzaj;Liczba operacji;Warto\u015b\u0107 operacji
        Uznania;1;2,00 PLN;
        Obci\u0105\u017cenia;1;5,00 PLN;
        \u0141\u0105cznie;2;-3,00 PLN;

        #Saldo pocz\u0105tkowe:;30,00 PLN;
        #Data ksi\u0119gowania;#Data operacji;#Opis operacji;#Tytu\u0142;#Nadawca/Odbiorca;#Numer konta;#Kwota;#Saldo po operacji;
        2027-02-03;2027-02-02;Przyklad;Tytul;Test;;-5,00 PLN;25,00 PLN;
        2027-02-05;2027-02-04;Przyklad;Tytul;Test;;2,00 PLN;27,00 PLN;

        ;;;;;;#Saldo ko\u0144cowe:;27,00 PLN;
        Dokument sporz\u0105dzony elektronicznie.
        """;
    var parser = new MBankStatementParser();
    var statement = parser.parse(cp1250(source.replace("\n", "\r\n")));
    assertThat(statement.account()).isEqualTo("00000000000000000000000000");
    assertThat(statement.from()).isEqualTo(LocalDate.of(2027, 2, 1));
    assertThat(statement.through()).isEqualTo(LocalDate.of(2027, 2, 28));
    assertThat(statement.transactions()).hasSize(2);
    assertThat(statement.closingBalance()).isEqualByComparingTo("27.00");
    assertThatThrownBy(() -> parser.parse(cp1250(source.replace("1;5,00", "1;4,00"))))
        .hasMessageContaining("totals");
  }

  @Test
  void rejectsABookingWithAConflictingCurrencyColumn() {
    var source =
        STATEMENT
            .replace("#Saldo po operacji\n", "#Saldo po operacji;#Waluta\n")
            .replace(";-10,00;90,00\n", ";-10,00;90,00;USD\n")
            .replace(";10,00;100,00\n", ";10,00;100,00;PLN\n");
    assertThatThrownBy(() -> new MBankStatementParser().parse(cp1250(source)))
        .hasMessageContaining("booking currency");
  }

  @Test
  void rejectsClosingBalanceInTheWrongStructuredColumn() {
    var source = STRUCTURED.replace("ko\u0144cowe;;;90,00", "ko\u0144cowe;90,00;;");
    assertThatThrownBy(() -> new MBankStatementParser().parse(cp1250(source)))
        .hasMessageContaining("positioned summary");
  }

  @Test
  void rejectsStructuredFooterDisagreementAndMismatchedCurrencySuffix() {
    var parser = new MBankStatementParser();
    assertThatThrownBy(() -> parser.parse(cp1250(STRUCTURED.replace("1;2;3", "2;1;3"))))
        .hasMessageContaining("count");
    assertThatThrownBy(
            () -> parser.parse(cp1250(STRUCTURED.replace("-10,00 PLN\n", "-9,00 PLN\n"))))
        .hasMessageContaining("totals");
    assertThatThrownBy(
            () -> parser.parse(cp1250(STRUCTURED.replace("-10,00 PLN;90", "-10,00 USD;90"))))
        .hasMessageContaining("currency");
  }

  private static final String STATEMENT =
      """
      #mBank;Historia operacji
      #Waluta;PLN
      #Saldo pocz\u0105tkowe;100,00

      #Data ksi\u0119gowania;#Data operacji;#Opis operacji;#Kwota;#Saldo po operacji
      2026-01-03;2026-01-02;"Zakup; ""\u0142\u00f3d\u017a""\";-10,00;90,00
      2026-01-03;2026-01-02;Anulowanie;10,00;100,00
      2026-01-03;2026-01-02;"Zakup; ""\u0142\u00f3d\u017a""\";-10,00;90,00

      #Liczba operacji;3
      #Suma uzna\u0144;10,00
      #Suma obci\u0105\u017ce\u0144;-20,00
      #Saldo ko\u0144cowe;90,00
      """;

  @Test
  void preservesPurchaseCancellationAndIdenticalRepeatInSourceOrder() {
    var statement = new MBankStatementParser().parse(cp1250(STATEMENT));

    assertThat(statement.currency()).isEqualTo("PLN");
    assertThat(statement.openingBalance()).isEqualByComparingTo("100.00");
    assertThat(statement.closingBalance()).isEqualByComparingTo("90.00");
    assertThat(statement.transactions())
        .extracting(MBankStatementParser.Transaction::amount)
        .containsExactly(
            new BigDecimal("-10.00"), new BigDecimal("10.00"), new BigDecimal("-10.00"));
    assertThat(statement.transactions())
        .extracting(MBankStatementParser.Transaction::description)
        .containsExactly(
            "Zakup; \"\u0142\u00f3d\u017a\"", "Anulowanie", "Zakup; \"\u0142\u00f3d\u017a\"");
    var first = statement.transactions().getFirst();
    assertThat(first.bookingDate()).isEqualTo(LocalDate.of(2026, 1, 3));
    assertThat(first.operationDate()).isEqualTo(LocalDate.of(2026, 1, 2));
  }

  @Test
  void rejectsRunningBalanceMismatchEvenIfClosingBalanceMatches() {
    assertThatThrownBy(
            () ->
                new MBankStatementParser()
                    .parse(cp1250(STATEMENT.replace("10,00;100,00", "10,00;99,99"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("running balance");
  }

  @Test
  void rejectsFooterCountMismatch() {
    assertThatThrownBy(
            () ->
                new MBankStatementParser()
                    .parse(cp1250(STATEMENT.replace("operacji;3", "operacji;2"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("transaction count");
  }

  @Test
  void preservesExplicitCounterpartyAccountFromReorderedHeader() {
    var withCounterparty =
        STATEMENT
            .replace(
                "#Data ksi\u0119gowania;#Data operacji",
                "#Data operacji;#Numer konta;#Data ksi\u0119gowania")
            .replace(
                "2026-01-03;2026-01-02;",
                "2026-01-02;PL00 0000 0000 0000 0000 0000 0000;2026-01-03;");

    var entry =
        new MBankStatementParser().parse(cp1250(withCounterparty)).transactions().getFirst();

    assertThat(entry.counterpartyAccount()).isEqualTo("00000000000000000000000000");
    assertThat(entry.bookingDate()).isEqualTo(LocalDate.of(2026, 1, 3));
  }

  private static byte[] cp1250(String source) {
    return source.getBytes(Charset.forName("windows-1250"));
  }
}
