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
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class MBankStatementParser {

  private static final Charset CP1250 = Charset.forName("windows-1250");
  private static final String BOOKING = "data ksi\u0119gowania";
  private static final String OPERATION = "data operacji";
  private static final String DESCRIPTION = "opis operacji";
  private static final String TITLE = "tytu\u0142";
  private static final String COUNTERPARTY_NAME = "nadawca/odbiorca";
  private static final String COUNTERPARTY_ACCOUNT = "numer konta";
  private static final String AMOUNT = "kwota";
  private static final String BALANCE = "saldo po operacji";
  private static final String CURRENCY = "waluta";
  private static final String ACCOUNT = "na rachunku";
  private static final String PERIOD = "za okres";
  private static final String OPENING = "saldo pocz\u0105tkowe";
  private static final String CLOSING = "saldo ko\u0144cowe";
  private static final String COUNT = "liczba operacji";
  private static final String CREDITS = "suma uzna\u0144";
  private static final String DEBITS = "suma obci\u0105\u017ce\u0144";
  private static final String SUMMARY = "podsumowanie";
  private static final String SUM = "suma operacji";
  private static final String SUMMARY_CREDITS = "uznania";
  private static final List<String> SUMMARY_LABELS =
      List.of(SUMMARY_CREDITS, "obci\u0105\u017cenia", "\u0142\u0105cznie");
  private static final DateTimeFormatter DOTTED_DATE =
      DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.ROOT)
          .withResolverStyle(ResolverStyle.STRICT);
  private static final Pattern DATE_RANGE =
      Pattern.compile(
          "(?:od\\s+)?([0-9]{4}-[0-9]{2}-[0-9]{2})\\s*(?:-|\\u2013|do)\\s*"
              + "([0-9]{4}-[0-9]{2}-[0-9]{2})",
          Pattern.CASE_INSENSITIVE);
  private static final Set<String> REQUIRED_COLUMNS =
      Set.of(BOOKING, OPERATION, DESCRIPTION, AMOUNT, BALANCE);
  private static final Set<String> TOTAL_FIELDS = Set.of(CLOSING, COUNT, CREDITS, DEBITS);

  public Statement parse(byte[] source) {
    var rows = new ArrayList<Transaction>();
    var metadata = new HashMap<String, List<String>>();
    Map<String, Integer> columns = null;
    int requiredWidth = 0;
    int headerWidth = 0;
    String pending = null;
    String currency = null;
    boolean footer = false;
    List<Integer> summaryColumns = null;
    boolean verticalSummaryHeader = false;
    var verticalSummary = new HashMap<String, List<String>>();
    try (var reader =
        new CSVReaderBuilder(
                new InputStreamReader(new ByteArrayInputStream(source), CP1250.newDecoder()))
            .withCSVParser(new RFC4180ParserBuilder().withSeparator(';').build())
            .build()) {
      String[] row;
      while ((row = reader.readNext()) != null) {
        int first = 0;
        while (first < row.length && row[first].isBlank()) {
          first++;
        }
        if (first == row.length) {
          continue;
        }
        String label = label(row[first]);
        if (label.equals("numer rachunku")) {
          label = ACCOUNT;
        }
        if (columns == null) {
          if (pending != null) {
            if (row[first].stripLeading().startsWith("#")) {
              throw invalid("missing statement field: " + pending);
            }
            put(metadata, pending, values(row, first));
            pending = null;
          } else if (first == 0 && (label.equals(BOOKING) || label.equals(OPERATION))) {
            columns = columns(row);
            requiredWidth =
                columns.values().stream().mapToInt(Integer::intValue).max().orElseThrow() + 1;
            headerWidth = row.length;
            currency = single(metadata, CURRENCY).strip();
            if (!currency.matches("[A-Z]{3}")) {
              throw invalid("invalid currency");
            }
          } else if (row.length >= 3
              && label(row[1]).equals(COUNT)
              && label(row[2]).equals("warto\u015b\u0107 operacji")
              && values(row, 3).isEmpty()) {
            if (verticalSummaryHeader) {
              throw invalid("duplicate structured summary header");
            }
            verticalSummaryHeader = true;
          } else if (verticalSummaryHeader && SUMMARY_LABELS.contains(label)) {
            put(verticalSummary, label, summaryValues(row, first, List.of(1, 2)));
          } else if (Set.of(CURRENCY, OPENING, ACCOUNT, PERIOD).contains(label)) {
            var inline = values(row, first + 1);
            if (inline.isEmpty()) {
              pending = label;
            } else {
              put(metadata, label, inline);
            }
          }
        } else if (label.equals(SUMMARY) || label.equals(SUMMARY_CREDITS)) {
          if (footer || verticalSummaryHeader) {
            throw invalid("invalid structured summary header");
          }
          summaryColumns = summaryColumns(row, label.equals(SUMMARY) ? first + 1 : first);
          footer = true;
        } else if (TOTAL_FIELDS.contains(label) || label.equals(SUM)) {
          footer = true;
          if (summaryColumns != null && (label.equals(COUNT) || label.equals(SUM))) {
            put(metadata, label, summaryValues(row, first, summaryColumns));
          } else if (summaryColumns != null && label.equals(CLOSING)) {
            put(metadata, label, summaryValues(row, first, List.of(summaryColumns.getLast())));
          } else {
            put(metadata, label, values(row, first + 1));
          }
        } else if (metadata.containsKey(CLOSING)
            && (label.startsWith("dokument wygenerowany")
                || label.startsWith("dokument sporz\u0105dzony")
                || label.startsWith("niniejszy dokument")
                || label.startsWith("mbank s.a."))) {
          footer = true;
        } else {
          if (footer
              || row.length < requiredWidth
              || row.length > headerWidth && !values(row, headerWidth).isEmpty()) {
            throw invalid("unexpected transaction row width or position");
          }
          rows.add(transaction(row, columns, currency));
        }
      }
    } catch (IOException | CsvValidationException e) {
      throw invalid("unreadable CP1250 CSV");
    }
    if (columns == null) {
      throw invalid("missing transaction header");
    }
    String account = null;
    if (metadata.containsKey(ACCOUNT)) {
      account = normalizePolishAccount(single(metadata, ACCOUNT));
      if (account == null) {
        throw invalid("invalid declared account");
      }
    }
    LocalDate from = null;
    LocalDate through = null;
    if (metadata.containsKey(PERIOD)) {
      var period = periodValues(metadata.get(PERIOD));
      try {
        from = periodDate(period.getFirst());
        through = periodDate(period.getLast());
      } catch (DateTimeParseException e) {
        throw invalid("invalid declared statement period");
      }
      if (from.isAfter(through)) {
        throw invalid("invalid declared statement period");
      }
      for (var row : rows) {
        if (row.bookingDate().isBefore(from) || row.bookingDate().isAfter(through)) {
          throw invalid("booking date outside the declared statement period");
        }
      }
    }
    BigDecimal opening = money(single(metadata, OPENING), currency);
    BigDecimal closing = money(single(metadata, CLOSING), currency);
    if (verticalSummaryHeader) {
      var totals = SUMMARY_LABELS.stream().map(key -> required(verticalSummary, key, 2)).toList();
      put(metadata, COUNT, totals.stream().map(List::getFirst).toList());
      put(metadata, SUM, totals.stream().map(List::getLast).toList());
    }
    reconcile(
        rows,
        metadata,
        summaryColumns != null || verticalSummaryHeader,
        verticalSummaryHeader,
        currency,
        opening,
        closing);
    return new Statement(
        checksum(source), account, from, through, currency, opening, closing, rows);
  }

  private static List<String> values(String[] row, int start) {
    return Arrays.stream(row, start, row.length).filter(cell -> !cell.isBlank()).toList();
  }

  private static List<String> periodValues(List<String> fields) {
    if (fields.size() == 2) {
      return fields;
    }
    if (fields.size() == 1) {
      var match = DATE_RANGE.matcher(fields.getFirst().strip());
      if (match.matches()) {
        return List.of(match.group(1), match.group(2));
      }
    }
    throw invalid("invalid declared statement period");
  }

  private static LocalDate periodDate(String value) {
    String date = value.strip();
    return date.contains(".") ? LocalDate.parse(date, DOTTED_DATE) : LocalDate.parse(date);
  }

  private static List<Integer> summaryColumns(String[] row, int start) {
    var indices = new ArrayList<Integer>();
    for (int index = start; index < row.length; index++) {
      if (!row[index].isBlank()) {
        indices.add(index);
      }
    }
    if (!indices.stream().map(index -> label(row[index])).toList().equals(SUMMARY_LABELS)) {
      throw invalid("invalid structured summary header");
    }
    return indices;
  }

  private static List<String> summaryValues(String[] row, int labelIndex, List<Integer> indices) {
    if (indices.getFirst() <= labelIndex || indices.getLast() >= row.length) {
      throw invalid("missing positioned summary values");
    }
    for (int index = labelIndex + 1; index < row.length; index++) {
      if (!indices.contains(index) && !row[index].isBlank()) {
        throw invalid("unexpected positioned summary value");
      }
    }
    return indices.stream().map(index -> row[index]).toList();
  }

  private static void put(Map<String, List<String>> metadata, String field, List<String> cells) {
    if (cells.isEmpty() || metadata.putIfAbsent(field, List.copyOf(cells)) != null) {
      throw invalid("missing or duplicate statement field: " + field);
    }
  }

  private static Map<String, Integer> columns(String[] row) {
    var columns = new HashMap<String, Integer>();
    for (int index = 0; index < row.length; index++) {
      String label = label(row[index]);
      if (!label.isEmpty() && columns.putIfAbsent(label, index) != null) {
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
    if (label.startsWith("#")) {
      label = label.substring(1).strip();
    }
    if (label.endsWith(":")) {
      label = label.substring(0, label.length() - 1).stripTrailing();
    }
    return label.toLowerCase(Locale.ROOT);
  }

  private static Transaction transaction(
      String[] row, Map<String, Integer> columns, String currency) {
    String bookingCurrency = optional(row, columns, CURRENCY);
    if (bookingCurrency != null && !currency.equals(bookingCurrency.strip())) {
      throw invalid("booking currency differs from declared currency");
    }
    String rawCounterpartyAccount = optional(row, columns, COUNTERPARTY_ACCOUNT);
    try {
      return new Transaction(
          LocalDate.parse(row[columns.get(BOOKING)].strip()),
          LocalDate.parse(row[columns.get(OPERATION)].strip()),
          row[columns.get(DESCRIPTION)],
          optional(row, columns, TITLE),
          optional(row, columns, COUNTERPARTY_NAME),
          counterpartyAccount(rawCounterpartyAccount),
          rawCounterpartyAccount,
          money(row[columns.get(AMOUNT)], currency),
          money(row[columns.get(BALANCE)], currency));
    } catch (DateTimeParseException e) {
      throw invalid("invalid transaction date");
    }
  }

  private static String optional(String[] row, Map<String, Integer> columns, String field) {
    Integer index = columns.get(field);
    return index == null || row[index].isBlank() ? null : row[index];
  }

  static String normalizePolishAccount(String value) {
    String normalized = compactAccount(value);
    if (normalized.startsWith("PL")) {
      normalized = normalized.substring(2);
    }
    return normalized.matches("[0-9]{26}") ? normalized : null;
  }

  public static String counterpartyAccount(String value) {
    if (value == null) {
      return null;
    }
    String polish = normalizePolishAccount(value);
    if (polish != null) {
      return polish;
    }
    String compact = compactAccount(value);
    return compact.matches("[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}") ? compact : value.strip();
  }

  private static String compactAccount(String value) {
    String compact = value.replaceAll("[\\s\\u00a0\\u202f]+", "").toUpperCase(Locale.ROOT);
    if (compact.startsWith("'")) {
      return compact.substring(
          1,
          compact.length() > 1 && compact.endsWith("'") ? compact.length() - 1 : compact.length());
    }
    return compact;
  }

  private static List<String> required(Map<String, List<String>> metadata, String field, int size) {
    var value = metadata.get(field);
    if (value == null || value.size() != size || value.stream().anyMatch(String::isBlank)) {
      throw invalid("missing or malformed statement field: " + field);
    }
    return value;
  }

  private static String single(Map<String, List<String>> metadata, String field) {
    return required(metadata, field, 1).getFirst();
  }

  private static BigDecimal money(String value, String currency) {
    String normalized = value.strip().replace('\u00a0', ' ').replace('\u202f', ' ');
    if (normalized.matches(".* [A-Z]{3}")) {
      if (!normalized.endsWith(" " + currency)) {
        throw invalid("statement amount currency differs from declared currency");
      }
      normalized = normalized.substring(0, normalized.length() - 4).stripTrailing();
    }
    if (!normalized.matches("[+-]?(?:[0-9]+|[0-9]{1,3}(?: [0-9]{3})+),[0-9]{2}")) {
      throw invalid("invalid statement amount");
    }
    return new BigDecimal(normalized.replace(" ", "").replace(',', '.'));
  }

  private static void reconcile(
      List<Transaction> rows,
      Map<String, List<String>> metadata,
      boolean structured,
      boolean debitMagnitude,
      String currency,
      BigDecimal opening,
      BigDecimal closing) {
    int creditCount = 0;
    BigDecimal credits = BigDecimal.ZERO;
    BigDecimal debits = BigDecimal.ZERO;
    for (Transaction row : rows) {
      if (row.amount().signum() > 0) {
        creditCount++;
        credits = credits.add(row.amount());
      } else {
        debits = debits.add(row.amount());
      }
    }
    if (structured) {
      var counts = required(metadata, COUNT, 3);
      checkCount(counts.get(0), creditCount);
      checkCount(counts.get(1), rows.size() - creditCount);
      checkCount(counts.get(2), rows.size());
      var amounts = required(metadata, SUM, 3);
      checkTotal(amounts.get(0), credits, currency);
      checkTotal(amounts.get(1), debitMagnitude ? debits.negate() : debits, currency);
      checkTotal(amounts.get(2), credits.add(debits), currency);
    } else {
      checkCount(single(metadata, COUNT), rows.size());
      checkTotal(single(metadata, CREDITS), credits, currency);
      checkTotal(single(metadata, DEBITS), debits, currency);
    }

    if (opening.add(credits).add(debits).compareTo(closing) != 0) {
      throw invalid("closing balance does not reconcile");
    }
    var balances = rows.stream().map(BalanceStep::from).toList();
    if (!balancesMatch(balances, opening) && !balancesMatch(balances.reversed(), opening)) {
      throw invalid("running balance does not reconcile");
    }
  }

  private static void checkCount(String value, int expected) {
    try {
      if (Integer.parseInt(value.strip()) == expected) {
        return;
      }
    } catch (NumberFormatException e) {
      throw invalid("invalid transaction count");
    }
    throw invalid("transaction count does not match footer");
  }

  private static void checkTotal(String value, BigDecimal expected, String currency) {
    if (money(value, currency).compareTo(expected) != 0) {
      throw invalid("transaction totals do not match footer");
    }
  }

  static boolean balancesMatch(List<BalanceStep> rows, BigDecimal balance) {
    for (var row : rows) {
      balance = balance.add(row.amount());
      if (balance.compareTo(row.balanceAfter()) != 0) {
        return false;
      }
    }
    return true;
  }

  record BalanceStep(BigDecimal amount, BigDecimal balanceAfter) {
    static BalanceStep from(Transaction row) {
      return new BalanceStep(row.amount(), row.balanceAfter());
    }
  }

  static String checksum(byte[] source) {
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
      String account,
      LocalDate from,
      LocalDate through,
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
      String title,
      String counterpartyName,
      String counterpartyAccount,
      String rawCounterpartyAccount,
      BigDecimal amount,
      BigDecimal balanceAfter) {}
}
