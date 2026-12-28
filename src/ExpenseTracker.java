import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.SheetsScopes;
import com.google.api.services.sheets.v4.model.ValueRange;
import com.google.auth.http.HttpCredentialsAdapter;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.plaid.client.ApiClient;
import com.plaid.client.model.AccountsGetRequest;
import com.plaid.client.model.AccountsGetRequestOptions;
import com.plaid.client.model.AccountsGetResponse;
import com.plaid.client.model.InvestmentTransaction;
import com.plaid.client.model.InvestmentTransactionType;
import com.plaid.client.model.InvestmentsTransactionsGetRequest;
import com.plaid.client.model.InvestmentsTransactionsGetRequestOptions;
import com.plaid.client.model.InvestmentsTransactionsGetResponse;
import com.plaid.client.model.Transaction;
import com.plaid.client.model.TransactionsGetRequest;
import com.plaid.client.model.TransactionsGetRequestOptions;
import com.plaid.client.model.TransactionsGetResponse;
import com.plaid.client.request.PlaidApi;

import retrofit2.Response;

/**
 * This is a program that updates a spreadsheet with transactions data from my personal bank
 * and credit card accounts. This is expected to be ran once a week on Sunday.
 */
public class ExpenseTracker {
    public static void main(String[] args) {
        try {
            updateSpreadSheet();
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1); // tells GitHub Actions the run failed
        }
    }

    public static void updateSpreadSheet() throws IOException, GeneralSecurityException {

        // Connect to the Google Sheet

        // Load in service account key
        ServiceAccountCredentials creds = ServiceAccountCredentials.fromStream(new ByteArrayInputStream(
                System.getenv("GOOGLE_SERVICE_ACCOUNT_JSON_KEY").getBytes(StandardCharsets.UTF_8)));
        HttpCredentialsAdapter requestInitializer = new HttpCredentialsAdapter(
                creds.createScoped(SheetsScopes.SPREADSHEETS));

        // Create the sheets API client
        Sheets googleSheet = new Sheets.Builder(GoogleNetHttpTransport.newTrustedTransport(),
                GsonFactory.getDefaultInstance(),
                requestInitializer)
                .setApplicationName("expense-tracker").build();

        // Perform full search then obtain rows
        List<List<Object>> rows = googleSheet.spreadsheets().values()
                .get(System.getenv("SHEET_ID"), "Sheet1!B:N")
                .setValueRenderOption("UNFORMATTED_VALUE")
                .setDateTimeRenderOption("FORMATTED_STRING")
                .execute()
                .getValues();

        // Construct Plaid transaction id set. Only look at the last 200
        // transactions reflected in the sheet. This is created to prevent any
        // duplicates from being processed by the new transaction get calls.
        Set<String> transactionIds = new HashSet<>();
        int transactionIdColumnIndex = 12;
        for (int i = Math.max(0, rows.size() - 200); i < rows.size(); i += 1) {
            List<Object> row = rows.get(i);
            if (row.size() > transactionIdColumnIndex && !row.get(transactionIdColumnIndex).toString().isBlank()) {
                String cellValue = row.get(transactionIdColumnIndex).toString();
                    transactionIds.add(cellValue.trim());
            }
        }

        // Construct Plaid Client
        Map<String, String> apiKeys = new HashMap<>();
        apiKeys.put("clientId", System.getenv("PLAID_CLIENT_ID"));
        apiKeys.put("secret", System.getenv("PLAID_SECRET"));
        ApiClient apiClient = new ApiClient(apiKeys);
        apiClient.setPlaidAdapter(ApiClient.Production);

        PlaidApi plaidClient = apiClient.createService(PlaidApi.class);

        /********      Main meat of the implementation below         ********/

        // Obtain the last row to use as a reference point for the transaction get call
        Row lastRowObject = constructLastRow(rows, transactionIds);

        // Start 2 weeks before in order to give room to gather any new transactions that were
        // pending previously which now are fully resolved.
        LocalDate fetchStart = lastRowObject.date.minusDays(14);

        List<Transaction> checking = fetchBankAccountTransactions(
          System.getenv("CHECKING_SAVING_ACCESS_TOKEN"), System.getenv("CHECKING_ACCOUNT_ID"), fetchStart, plaidClient);

        // Credit card purchases come out of checking (column C), so process them thru
        // my checking account transactions
        checking.addAll(fetchBankAccountTransactions(System.getenv("CREDIT_CARD_ACCESS_TOKEN"),
                System.getenv("CREDIT_CARD_1_ACCOUNT_ID"), fetchStart, plaidClient));
        checking.addAll(fetchBankAccountTransactions(System.getenv("CREDIT_CARD_ACCESS_TOKEN"),
                System.getenv("CREDIT_CARD_2_ACCOUNT_ID"), fetchStart, plaidClient));


        List<Transaction> savings = fetchBankAccountTransactions(
          System.getenv("CHECKING_SAVING_ACCESS_TOKEN"), System.getenv("SAVINGS_ACCOUNT_ID"), fetchStart, plaidClient);

        List<Transaction> hysa = fetchBankAccountTransactions(
          System.getenv("HYSA_ACCESS_TOKEN"), System.getenv("HYSA_ACCOUNT_ID"), fetchStart,
          plaidClient);

        List<InvestmentTransaction> investment = fetchInvestmentTransactions(
                System.getenv("INVESTMENT_ACCESS_TOKEN"), System.getenv("INVESTMENT_ACCOUNT_ID"), fetchStart, plaidClient);

        // Now drop transactions due any of the following:
        //
        // 1. With ids already in column n.
        // 2. Transactions that are reflecting that a balance has been paid off
        // 3. External withdrawals from checking account for credit card purchases.
        // 4. Pending transactions
        //
        // Removing these avoid double counting transactions

        // Card purchases are only available from 9/29/26, so keep the external withdrawals
        LocalDate cardStart = LocalDate.of(2026, 9, 29);
        checking.removeIf(
                t -> transactionIds.contains(t.getTransactionId()) ||
                     Boolean.TRUE.equals(t.getPending()) ||
                     (isCardPayment(t.getName()) && !t.getDate().isBefore(cardStart)));

        savings.removeIf(
                t -> transactionIds.contains(t.getTransactionId()) ||
                Boolean.TRUE.equals(t.getPending()));

        hysa.removeIf(
                t -> transactionIds.contains(t.getTransactionId()) ||
                Boolean.TRUE.equals(t.getPending()));

        // Investment transactions are never pending, but ensure that buys and sells are
        // removed from the investment account and transactions already in column n
        // aren't processed again.
        investment.removeIf(t -> transactionIds.contains(t.getInvestmentTransactionId())
                || t.getType() == InvestmentTransactionType.BUY
                || t.getType() == InvestmentTransactionType.SELL);

        // Now take every transaction, process them chronologically, and update the
        // google sheet.
        List<BigDecimal> currentAccountBalances = new ArrayList<>(lastRowObject.accountBalances);

        applyTransactions(checking, savings, hysa, investment, currentAccountBalances, plaidClient, googleSheet, lastRowObject.rowNum + 1, lastRowObject.date, transactionIds);
    }

    private static Row constructLastRow(List<List<Object>> rows, Set<String> transactionIds) {
        List<Object> lastRow = rows.get(rows.size() - 1);

        LocalDate date = LocalDate.parse(lastRow.get(0).toString(),
                DateTimeFormatter.ofPattern("M/d/yy"));

        // Columns C–G: balances. A blank cell comes back as "" and should count as 0.
        List<BigDecimal> balances = new ArrayList<>();
        for (int i = 1; i <= 5; i += 1) {
            String cell = i < lastRow.size() ? lastRow.get(i).toString() : "";
            balances.add(cell.isBlank()
                    ? BigDecimal.ZERO
                    : new BigDecimal(cell).setScale(2, RoundingMode.HALF_UP));
            // round to the nearest hundreds place
        }

        // Column H: the description
        String description = lastRow.size() > 6 ? lastRow.get(6).toString() : "";

        // Print out the row neatly
        Row lastRowObject = new Row(rows.size(), date, balances, description, transactionIds);

        return lastRowObject;
    }

    /**
     * Whether a transaction is a credit card payment from either the credit card account
     * or the account (checking) funding the payment.
     */
    private static boolean isCardPayment(String name) {
        String n = name.toLowerCase();
        String credit_card_1 = System.getenv("CREDIT_CARD_ACCOUNT_NAME_1");
        String credit_card_2 = System.getenv("CREDIT_CARD_ACCOUNT_NAME_2");

        boolean checkingSide = n.startsWith("external withdrawal") &&
                              (n.contains(credit_card_1) || n.contains(credit_card_2));

        // First half is credit card acct 1  way to pay off balance. The second half is credit
        // card acct 2 method to pay off a balance before these accounts were merged into the
        // same parent credit card company
        boolean cardSide = (n.contains(credit_card_1) && n.contains("pymt")) ||
                            n.contains("internet payment");
        return checkingSide || cardSide;
    }

    private static List<Transaction> fetchBankAccountTransactions(String accessToken, String accountId,
            LocalDate startDate, PlaidApi plaidClient) throws IOException {
        List<Transaction> accountTransactions = new ArrayList<>();
        LocalDate endDate = LocalDate.now();
        List<String> accountIds = List.of(accountId);

        TransactionsGetRequest request = new TransactionsGetRequest()
                .accessToken(accessToken)
                .startDate(startDate)
                .endDate(LocalDate.now())
                .options(new TransactionsGetRequestOptions().accountIds(accountIds));

        Response<TransactionsGetResponse> response = plaidClient.transactionsGet(request).execute();

        // Handle errors
        if (!response.isSuccessful()) {
            throw new IOException("Plaid error: " + response.errorBody().string());
        }

        accountTransactions.addAll(response.body().getTransactions());

        // Get remaining pages of transactions
        while (accountTransactions.size() < response.body().getTotalTransactions()) {
            request = new TransactionsGetRequest()
                    .accessToken(accessToken)
                    .startDate(startDate)
                    .endDate(endDate)
                    .options(new TransactionsGetRequestOptions()
                            .accountIds(accountIds).offset(accountTransactions.size()));

            response = plaidClient.transactionsGet(request).execute();

            // Check for errors
            if (!response.isSuccessful()) {
                throw new IOException("Plaid error: " + response.errorBody().string());
            }

            accountTransactions.addAll(response.body().getTransactions());
        }

        return accountTransactions;
    }

    private static List<InvestmentTransaction> fetchInvestmentTransactions(String accessToken,
            String accountId, LocalDate startDate, PlaidApi plaidClient) throws IOException {
        List<InvestmentTransaction> transactions = new ArrayList<>();
        LocalDate endDate = LocalDate.now();
        List<String> accountIds = List.of(accountId);

        // First page
        InvestmentsTransactionsGetRequest request = new InvestmentsTransactionsGetRequest()
                .accessToken(accessToken)
                .startDate(startDate)
                .endDate(endDate)
                .options(new InvestmentsTransactionsGetRequestOptions()
                        .accountIds(accountIds));
        Response<InvestmentsTransactionsGetResponse> response = plaidClient.investmentsTransactionsGet(request)
                .execute();

        if (!response.isSuccessful()) {
            throw new IOException("Plaid: " + response.errorBody().string());
        }

        transactions.addAll(response.body().getInvestmentTransactions());

        // Remaining pages of transactions
        while (transactions.size() < response.body().getTotalInvestmentTransactions()) {
            request = new InvestmentsTransactionsGetRequest()
                    .accessToken(accessToken)
                    .startDate(startDate)
                    .endDate(endDate)
                    .options(new InvestmentsTransactionsGetRequestOptions()
                            .accountIds(accountIds)
                            .offset(transactions.size()));
            response = plaidClient.investmentsTransactionsGet(request).execute();
            if (!response.isSuccessful()) {
                throw new IOException("Plaid: " + response.errorBody().string());
            }
            transactions.addAll(response.body().getInvestmentTransactions());
        }

        return transactions;
    }

    /**
     * Perform the entire write flow for writing transactions to the spreadsheet.
     *
     * First is sorts the transactions and selects 1 from the retreived transactions starting from
     * "startDate".
     *
     * Next, before processing such a transaction is checks whether there should be
     * HYSA interest calculations accounted for before the date of the selected transaction to write
     * to the spreadsheet. If so, it updates the spreadsheet to account for such an interest payment
     *
     * Following this, the selected transaction is written to the spreadsheet. This is done for all
     * fetched transactions that have yet to be processed and is meaningful to reflect in the
     * spreadsheet.
     *
     * Lastly, a balance synchornization row update is performed at the very end. This ensure that
     * after logging the most recent transactions after this execution, the balances in the
     * spreadsheet are accurate.
     * @param checking - New transactions from the checking account
     * @param savings - New transactions from the savings account
     * @param hysa - New transactions from the HYSA account
     * @param investment - New transactions from the investment account, without buys and sells
     * @param currentAccountBalances - Running balances for columns C–G. Updated in place as
     *                                 transactions are written
     * @param plaidClient - Connection to plaid
     * @param googleSheet - Sheets API client
     * @param rowNum - The first sheet row to write to
     * @param startDate - The date the transaction search started from. Used to find the next
     *                    interest payment
     * @param transactionIds - Ids already in column N. Meant to guard against processing
     *                         duplicate transactions
     * @throws IOException - If a sheets write or a plaid balance request fails
     */
    private static void applyTransactions(List<Transaction> checking,
      List<Transaction> savings, List<Transaction> hysa, List<InvestmentTransaction> investment, List<BigDecimal> currentAccountBalances, PlaidApi plaidClient, Sheets googleSheet,
      int rowNum, LocalDate startDate, Set<String> transactionIds) throws IOException {


        // Sort accounts from earliest to the latest transactions
        checking.sort((a, b) -> {
            return a.getDate().compareTo(b.getDate());
        });
        savings.sort((a, b) -> {
            return a.getDate().compareTo(b.getDate());
        });
        hysa.sort((a, b) -> {
            return a.getDate().compareTo(b.getDate());
        });
        investment.sort((a, b) -> {
            return a.getDate().compareTo(b.getDate());
        });

        // Keep pointers to the current transaction process across all accounts
        int checkingIdx = 0;
        int savingsIdx = 0;
        int hysaIdx = 0;
        int investmentIdx = 0;

        // 0-> checking, 1-> savings, 2 -> hysa, 3 -> investment
        LocalDate[] nextTransactionDates = new LocalDate[4];

        if (checkingIdx < checking.size()) {
            nextTransactionDates[0] = checking.get(checkingIdx).getDate();
        } else {
            nextTransactionDates[0] = LocalDate.MAX;
        }

        if (savingsIdx < savings.size()) {
            nextTransactionDates[1] = savings.get(savingsIdx).getDate();
        } else {
            nextTransactionDates[1] = LocalDate.MAX;
        }

        if (hysaIdx < hysa.size()) {
            nextTransactionDates[2] = hysa.get(hysaIdx).getDate();
        } else {
            nextTransactionDates[2] = LocalDate.MAX;
        }

        if (investmentIdx < investment.size()) {
            nextTransactionDates[3] = investment.get(investmentIdx).getDate();
        } else {
            nextTransactionDates[3] = LocalDate.MAX;
        }

        // Second HYSA account related logic:
        // The next 15th to record an interest payment for: the first 15th on or after
        // the fetch start date
        LocalDate nextInterestDate = startDate.withDayOfMonth(15);
        if (nextInterestDate.isBefore(startDate)) {
            nextInterestDate = nextInterestDate.plusMonths(1);
        }

        // Write all transactions in accounts to Spreadsheet
        while (checkingIdx < checking.size() || savingsIdx < savings.size() ||
               hysaIdx < hysa.size() || investmentIdx < investment.size()) {

            // Identify the transaction from all accounts that occurred the earliest
            LocalDate nextTransactionDate = LocalDate.MAX;
            int account = -1;

            for (int i = 0; i < nextTransactionDates.length; i += 1) {
                LocalDate accountNextTransactionDate = nextTransactionDates[i];

                // Update account to process next transaction if it is the earliest we have seen
                // so far
                if (accountNextTransactionDate.isBefore(nextTransactionDate)) {
                    account = i;
                    nextTransactionDate = accountNextTransactionDate;
                }
            }

            // Record an interest payment for every 15th that comes before this transaction.
            // A month-based ID is used in column N to prevent a re-run from
            // writing the same month twice.
            while (nextInterestDate.isBefore(nextTransactionDate)) {
                // Take the form INTEREST-<YYYY>-<MM>
                String interestId = "INTEREST-" + YearMonth.from(nextInterestDate);

                if (!transactionIds.contains(interestId)) {
                  // write the interest row with interestId in column N, then rowNum += 1
                  rowNum = writeInterestTransactionToSpreadSheet(interestId, nextInterestDate, currentAccountBalances, rowNum, googleSheet);
                }
                nextInterestDate = nextInterestDate.plusMonths(1);
            }

            // Write a transaction to the spreadsheet.
            if (account == 0) {

                int[] results = writeTransactionToSpreadSheet(account, currentAccountBalances, rowNum, googleSheet, checking, checkingIdx);

                // Set up for the next row
                rowNum = results[0];
                checkingIdx = results[1];

                nextTransactionDates[account] = checkingIdx < checking.size()
                        ? checking.get(checkingIdx).getDate()
                        : LocalDate.MAX;

            } else if (account == 1) {
                int[] results = writeTransactionToSpreadSheet(account, currentAccountBalances, rowNum, googleSheet, savings, savingsIdx);

                // Set up for the next row
                rowNum = results[0];
                savingsIdx = results[1];

                nextTransactionDates[account] = savingsIdx < savings.size()
                        ? savings.get(savingsIdx).getDate()
                        : LocalDate.MAX;

            } else if (account == 2) {
                int[] results = writeTransactionToSpreadSheet(account, currentAccountBalances, rowNum, googleSheet, hysa, hysaIdx);

                // Set up for the next row
                rowNum = results[0];
                hysaIdx = results[1];

                nextTransactionDates[account] = hysaIdx < hysa.size()
                        ? hysa.get(hysaIdx).getDate()
                        : LocalDate.MAX;

            } else {
                int[] results = writeTransactionToSpreadSheet(account + 1, currentAccountBalances, rowNum, googleSheet, investment, investmentIdx);

                // Set up for the next row
                rowNum = results[0];
                investmentIdx = results[1];

                nextTransactionDates[account] = investmentIdx < investment.size()
                        ? investment.get(investmentIdx).getDate()
                        : LocalDate.MAX;
            }
        }

        // Write one last row with the most up to date value of the balance across all the
        // accounts. Use plaid api to get account balances. The exception is column F since that
        // account isn't linkable via Plaid yet.
        List<BigDecimal> latestBalances = new ArrayList<>(currentAccountBalances);

        latestBalances.set(0, fetchBalance(System.getenv("CHECKING_SAVING_ACCESS_TOKEN"),
        System.getenv("CHECKING_ACCOUNT_ID"), plaidClient, 0));
        latestBalances.set(1, fetchBalance(System.getenv("CHECKING_SAVING_ACCESS_TOKEN"),
        System.getenv("SAVINGS_ACCOUNT_ID"), plaidClient, 1));
        latestBalances.set(2, fetchBalance(System.getenv("HYSA_ACCESS_TOKEN"),
        System.getenv("HYSA_ACCOUNT_ID"), plaidClient, 2));
        latestBalances.set(4, fetchBalance(System.getenv("INVESTMENT_ACCESS_TOKEN"),
        System.getenv("INVESTMENT_ACCOUNT_ID"), plaidClient, 4));

        // Perform full search of spreadsheet to obtain the date of the last row written
        List<List<Object>> rows = googleSheet.spreadsheets().values()
                .get(System.getenv("SHEET_ID"), "Sheet1!B:N")
                .setValueRenderOption("UNFORMATTED_VALUE")
                .setDateTimeRenderOption("FORMATTED_STRING")
                .execute()
                .getValues();

                Row lastRow = constructLastRow(rows, transactionIds);

        writeRow(googleSheet, rowNum, lastRow.date, latestBalances, "Rebalancing!", "Balance update - " + lastRow.date);
      }

    /**
     *
     * Writes one transaction to the sheet as a new row and updates the running
     * balances.
     *
     * The transaction's own column goes down by its amount (Plaid's sign rule:
     * positive = money out, negative = money in). If the name mentions the second hysa, the
     * column for this account (F) also changes by the opposite amount. This is done since
     * this account can't be linked through Plaid currently.
     *
     * The row written is: B date, C–G balances after this
     * transaction, H description in the form of "name ($amount)", I–M blank,
     * N the Plaid transaction ID, O the net-worth formula.
     *
     * @param accountNum              index in {@code currentAccountBalances} of the
     *                                account this transaction belongs to
     *                                (0 = checking/C, 1 = savings/D,
     *                                2 = high yield savings acct/E, 3 = hysa 2/F,
     *                                4 = investment/G)
     * @param currentAccountBalances  running balances for columns C–G; updated in
     *                                place
     * @param rowNum                  sheet row to write to
     * @param googleSheet             Sheets API client
     * @param account                 the account's transactions, as Plaid
     *                                {@link Transaction}s or
     *                                {@link InvestmentTransaction}s
     * @param accountTransactionIndex index in {@code account} of the transaction to
     *                                write
     * @return {@code {next row number, next transaction index}}
     * @throws IOException              if the write to the sheet fails
     * @throws IllegalArgumentException if {@code account} holds something other
     *                                  than a Plaid transaction
     */
    private static int[] writeTransactionToSpreadSheet(int accountNum,
      List<BigDecimal> currentAccountBalances, int rowNum, Sheets googleSheet,
      List<?> account, int accountTransactionIndex) throws IOException {

        Object o = account.get(accountTransactionIndex);
        LocalDate date;
        double amount;
        String name;
        String id;

        if (o instanceof Transaction t) {
            date = t.getDate();
            amount = t.getAmount();
            name = t.getName();
            id = t.getTransactionId();
        } else if (o instanceof InvestmentTransaction t) {
            date = t.getDate();
            amount = t.getAmount();
            name = t.getName();
            id = t.getInvestmentTransactionId();
        } else {
            throw new IllegalArgumentException("Unknown transaction type: " + o.getClass());
        }


        // Positive -> Lost money, Negative -> Received money
        BigDecimal transactionAmount = BigDecimal.valueOf(amount).setScale(2, RoundingMode.HALF_UP);

        // Adjust the directly account
        currentAccountBalances.set(accountNum, currentAccountBalances.get(accountNum).subtract(transactionAmount));

        // Update hysa 2 account if need be as it isn't linked
        String transactionDescription = name;
        String lowerCaseTransactionDescription = transactionDescription.toLowerCase();

        if (lowerCaseTransactionDescription.contains(System.getenv("SECOND_HYSA_NAME"))) {
            // Using add to perform the opposite operation on the second hysa than
            // source account of this transaction
            currentAccountBalances.set(3, currentAccountBalances.get(3).add(transactionAmount));
        }

        // Descriptions are name and not amount
        String description = name + " ($" + transactionAmount.abs() + ")";
        writeRow(googleSheet, rowNum, date, currentAccountBalances, description, id);

        // Set up for the next row and transaction to consider from this account
        return new int[] { rowNum + 1, accountTransactionIndex + 1 };
    }

    /**
     *
     * Write a single interest rate transaction entry to the Google Sheet. Meant to be ran once
     * a per month on the 15th during a update of the spreadsheet (updateSpreadsheet). Triggered
     * when an update includes transactions that occur on this date.
     *
     *
     * @param interestId - Id for the interest transaction. Meant to guard against duplicate
     *                     interest transactions. In the format "INTEREST-<YYYY>-<MM>"
     * @param date - The date of which the transaction took place
     * @param currentAccountBalances
     * @param rowNum - sheet row to write to
     * @param googleSheet - Sheets API client
     * @return - The next row number in the connected Google Sheet
     * @throws IOException - If the sheets write fails
     */
    private static int writeInterestTransactionToSpreadSheet(String interestId, LocalDate date, List<BigDecimal> currentAccountBalances, int rowNum, Sheets googleSheet) throws IOException {

      // Calculate the interest
      BigDecimal accountBalance = currentAccountBalances.get(3);
      double annualRate = Double.parseDouble(System.getenv("SECOND_HYSA_APY")); // interest rate as a fraction, e.g. 0.015
      long days = ChronoUnit.DAYS.between(date.minusMonths(1), date); // days since the previous 15th

      // Simple interest since the previous 15th: balance × annual rate × days / 365
      BigDecimal interest = accountBalance
              .multiply(BigDecimal.valueOf(annualRate))
              .multiply(BigDecimal.valueOf(days))
              .divide(BigDecimal.valueOf(365), MathContext.DECIMAL64) // keep 16 significant digits
              .setScale(2, RoundingMode.HALF_UP); // round to cents

      // Update the balance + create description
      currentAccountBalances.set(3, currentAccountBalances.get(3).add(interest));
      String description = System.getenv("SECOND_HYSA_NAME") + " Interest" + " ($" + interest.abs()
                           + ")";

      writeRow(googleSheet, rowNum, date, currentAccountBalances, description, interestId);

      return rowNum + 1;
    }

    /**
     * Writes one row (columns B–O) to the sheet. If the Sheets per minute quota
     * is hit, waits 90 seconds and retry once.
     *
     * @param googleSheet - Sheets API client
     * @param rowNum - sheet row to write to
     * @param date - date for column B
     * @param balances - balances after this entry, for columns C–G
     * @param description - text for column H
     * @param id - ID for column N, used to skip duplicates on later runs
     * @throws IOException - if the write fails, or the retry fails too
     */
    private static void writeRow(Sheets googleSheet, int rowNum, LocalDate date,
            List<BigDecimal> balances, String description, String id) throws IOException {

        List<Object> row = new ArrayList<>();
        row.add(date.format(DateTimeFormatter.ofPattern("M/d/yy"))); // Col B
        // Col C-G. The "$" makes Sheets store a number with currency formatting, the same as
        // typing it in by hand
        for (BigDecimal balance : balances) {
            row.add((balance.signum() < 0 ? "-$" : "$") + balance.abs().toPlainString());
        }
        row.add(description); // Col H
        row.addAll(Collections.nCopies(5, "")); // Col I-M should be blank
        row.add(id); // Col N
        row.add("=SUM(C" + rowNum + ":G" + rowNum + ")"); // Col O

        // Constructing the row in a form compatible with the Google Sheets API
        ValueRange body = new ValueRange().setValues(List.of(row));

        // Writing the row to rowNum row.
        Sheets.Spreadsheets.Values.Update writeRequest = googleSheet.spreadsheets().values()
                .update(System.getenv("SHEET_ID"), "Sheet1!B" + rowNum + ":O" + rowNum, body)
                .setValueInputOption("USER_ENTERED");


        try {
            // Stay under Google's limit of 60 writes per minute by sleep a sec between calls
            Thread.sleep(Duration.ofSeconds(1));
            writeRequest.execute();
        } catch (GoogleJsonResponseException e) {
            if (e.getStatusCode() != 429) {
                if (e.getDetails() != null) {
                    System.err.println(e.getDetails());
                }
                throw e; // not a quota error: fail the run
            }

            // Quota hit: sleep for a minute and 30 seconds, then retry once
            try {
                Thread.sleep(Duration.ofSeconds(90));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting to retry the sheet write", ie);
            }

            // Retry
            writeRequest.execute();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while pausing before a sheet write", ie);
        } catch (Exception e) {
            e.printStackTrace();
            throw e;
        }
    }

    /**
     *
     * Row is a package collection of the columns values for a singular row in my spreadsheet.
     */
    private static class Row {
        private int rowNum;
        private LocalDate date;
        private List<BigDecimal> accountBalances; // holds balances across all accounts
        private String description;

        public Row(int r, LocalDate d, List<BigDecimal> ab, String de, Set<String> si) {
            this.rowNum = r;
            this.date = d;
            this.accountBalances = new ArrayList<>(ab);
            this.description = de;
        }

        @Override
        public String toString() {
            return "rowNum: " + rowNum + "\n" + "date: " + date + "\n" + "accountBalances: "
                    + accountBalances + "\n"
                    + "description: " + description + "\n";
        }
    }

    /**
     * Retrives the balance for a specific account via Plaid using the "/accounts/get" endpoint.
     * The returned values uses cached information instead of the most up to date value.
     * @param accessToken - Access token for the account. A digital login to the institution
     * @param accountId - A plaid id for an account
     * @param plaidClient - Connection to plaid
     * @return - Balance for the specified account
     * @throws IOException - If something goes wrong then making a request with the plaid clientxs
     */
    private static BigDecimal fetchBalance(String accessToken, String accountId, PlaidApi plaidClient, int accountNum)
            throws IOException {
        AccountsGetRequest request = new AccountsGetRequest()
                .accessToken(accessToken)
                .options(new AccountsGetRequestOptions().accountIds(List.of(accountId)));

        Response<AccountsGetResponse> response = plaidClient.accountsGet(request).execute();
        if (!response.isSuccessful()) {
            throw new IOException("Plaid error: " + response.errorBody().string());
        }

        Double current = response.body().getAccounts().get(0).getBalances().getCurrent();
        if (current == null) {
            throw new IOException("Plaid returned no balance for account " + accountNum);
        }
        return BigDecimal.valueOf(current).setScale(2, RoundingMode.HALF_UP);
    }
}
