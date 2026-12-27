package com.smartbox.investory.integrations.bank;

import com.opencsv.CSVReaderBuilder;
import com.opencsv.RFC4180ParserBuilder;
import com.opencsv.exceptions.CsvValidationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class MBankStatementParser {

  private static final Charset CP1250 = Charset.forName("windows-1250");
  private static final String BOOKING = "data ksi\u0119gowania";
  private static final String OPERATION = "data operacji";
  private static final String DESCRIPTION = "opis operacji";
  private static final String COUNTERPARTY_ACCOUNT = "numer konta";
  private static final String AMOUNT = "kwota";
  private static final String BALANCE = "saldo po operacji";
  private static final String CURRENCY = "waluta";
  private static final String OPENING = "saldo pocz\u0105tkowe";
  private static final String CLOSING = "saldo ko\u0144cowe";
  private static final String COUNT = "liczba operacji";
  private static final String CREDITS = "suma uzna\u0144";
  private static final String DEBITS = "suma obci\u0105\u017ce\u0144";
  private static final Set<String> REQUIRED_COLUMNS =
      Set.of(BOOKING, OPERATION, DESCRIPTION, AMOUNT, BALANCE);
  private static final Set<String> TOTAL_FIELDS = Set.of(CLOSING, COUNT, CREDITS, DEBITS);

  public Statement parse(byte[] source) {
    var rows = new ArrayList<Transaction>();
    var metadata = new HashMap<String, String>();
    Map<String, Integer> columns = null;
    boolean footer = false;
    try (var reader =
        new CSVReaderBuilder(
                new InputStreamReader(new ByteArrayInputStream(source), CP1250.newDecoder()))
            .withCSVParser(new RFC4180ParserBuilder().withSeparator(';').build())
            .build()) {
      String[] row;
      while ((row = reader.readNext()) != null) {
        if (blank(row)) {
          continue;
        }
        String label = label(row[0]);
        if (columns == null && (label.equals(BOOKING) || label.equals(OPERATION))) {
          columns = columns(row);
        } else if (columns == null || row[0].stripLeading().startsWith("#")) {
          if (columns != null) {
            footer = true;
          }
          if (label.equals(CURRENCY) || label.equals(OPENING) || TOTAL_FIELDS.contains(label)) {
            if (row.length < 2 || row[1].isBlank() || metadata.putIfAbsent(label, row[1]) != null) {
              throw invalid("missing or duplicate statement field: " + label);
            }
          }
        } else {
          if (footer || row.length != columns.size()) {
            throw invalid("unexpected transaction row width or position");
          }
          rows.add(transaction(row, columns));
        }
      }
    } catch (IOException | CsvValidationException e) {
      throw invalid("unreadable CP1250 CSV");
    }
    if (columns == null) {
      throw invalid("missing transaction header");
    }
    String currency = required(metadata, CURRENCY).strip();
    if (!currency.matches("[A-Z]{3}")) {
      throw invalid("invalid currency");
    }
    BigDecimal opening = money(required(metadata, OPENING));
    BigDecimal closing = money(required(metadata, CLOSING));
    reconcile(rows, metadata, opening, closing);
    return new Statement(checksum(source), currency, opening, closing, rows);
  }

  private static boolean blank(String[] row) {
    for (String cell : row) {
      if (!cell.isBlank()) {
        return false;
      }
    }
    return true;
  }

  private static Map<String, Integer> columns(String[] row) {
    var columns = new HashMap<String, Integer>();
    for (int index = 0; index < row.length; index++) {
      String label = label(row[index]);
      if (columns.putIfAbsent(label, index) != null) {
        throw invalid("duplicate transaction column");
      }
    }
    if (!columns.keySet().containsAll(REQUIRED_COLUMNS)) {
      throw invalid("missing required transaction columns");
    }
    return columns;
  }

  private static String label(String value) {
    String label = value.strip();
    return (label.startsWith("#") ? label.substring(1).strip() : label).toLowerCase(Locale.ROOT);
  }

  private static Transaction transaction(String[] row, Map<String, Integer> columns) {
    try {
      return new Transaction(
          LocalDate.parse(row[columns.get(BOOKING)].strip()),
          LocalDate.parse(row[columns.get(OPERATION)].strip()),
          row[columns.get(DESCRIPTION)],
          columns.containsKey(COUNTERPARTY_ACCOUNT)
              ? normalizePolishAccount(row[columns.get(COUNTERPARTY_ACCOUNT)])
              : null,
          money(row[columns.get(AMOUNT)]),
          money(row[columns.get(BALANCE)]));
    } catch (DateTimeParseException e) {
      throw invalid("invalid transaction date");
    }
  }

  static String normalizePolishAccount(String value) {
    String normalized = value.replaceAll("[\\s\\u00a0\\u202f]+", "").toUpperCase(Locale.ROOT);
    if (normalized.startsWith("PL")) {
      normalized = normalized.substring(2);
    }
    return normalized.matches("[0-9]{26}") ? normalized : null;
  }

  private static String required(Map<String, String> metadata, String field) {
    String value = metadata.get(field);
    if (value == null) {
      throw invalid("missing statement field: " + field);
    }
    return value;
  }

  private static BigDecimal money(String value) {
    String normalized = value.strip().replace('\u00a0', ' ').replace('\u202f', ' ');
    if (!normalized.matches("[+-]?(?:[0-9]+|[0-9]{1,3}(?: [0-9]{3})+),[0-9]{2}")) {
      throw invalid("invalid statement amount");
    }
    return new BigDecimal(normalized.replace(" ", "").replace(',', '.'));
  }

  private static void reconcile(
      List<Transaction> rows,
      Map<String, String> metadata,
      BigDecimal opening,
      BigDecimal closing) {
    int declaredCount;
    try {
      declaredCount = Integer.parseInt(required(metadata, COUNT).strip());
    } catch (NumberFormatException e) {
      throw invalid("invalid transaction count");
    }
    if (declaredCount != rows.size()) {
      throw invalid("transaction count does not match footer");
    }
    BigDecimal credits = BigDecimal.ZERO;
    BigDecimal debits = BigDecimal.ZERO;
    for (Transaction row : rows) {
      if (row.amount().signum() > 0) {
        credits = credits.add(row.amount());
      } else {
        debits = debits.add(row.amount());
      }
    }
    if (credits.compareTo(money(required(metadata, CREDITS))) != 0
        || debits.compareTo(money(required(metadata, DEBITS))) != 0) {
      throw invalid("transaction totals do not match footer");
    }
    if (opening.add(credits).add(debits).compareTo(closing) != 0) {
      throw invalid("closing balance does not reconcile");
    }
    if (!balancesMatch(rows, opening) && !balancesMatch(rows.reversed(), opening)) {
      throw invalid("running balance does not reconcile");
    }
  }

  private static boolean balancesMatch(List<Transaction> rows, BigDecimal balance) {
    for (Transaction row : rows) {
      balance = balance.add(row.amount());
      if (balance.compareTo(row.balanceAfter()) != 0) {
        return false;
      }
    }
    return true;
  }

  private static String checksum(byte[] source) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static IllegalArgumentException invalid(String reason) {
    return new IllegalArgumentException("Invalid mBank statement: " + reason);
  }

  public record Statement(
      String checksum,
      String currency,
      BigDecimal openingBalance,
      BigDecimal closingBalance,
      List<Transaction> transactions) {
    public Statement {
      transactions = List.copyOf(transactions);
    }
  }

  public record Transaction(
      LocalDate bookingDate,
      LocalDate operationDate,
      String description,
      String counterpartyAccount,
      BigDecimal amount,
      BigDecimal balanceAfter) {}
}
