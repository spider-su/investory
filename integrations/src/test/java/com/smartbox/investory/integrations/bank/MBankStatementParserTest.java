package com.smartbox.investory.integrations.bank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class MBankStatementParserTest {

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
