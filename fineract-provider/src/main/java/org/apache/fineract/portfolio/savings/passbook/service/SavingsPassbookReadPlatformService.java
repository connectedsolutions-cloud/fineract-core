package org.apache.fineract.portfolio.savings.passbook.service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.accountdetails.domain.AccountType;
import org.apache.fineract.portfolio.note.domain.Note;
import org.apache.fineract.portfolio.note.domain.NoteRepository;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransactionRepository;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountNotFoundException;
import org.apache.fineract.portfolio.savings.passbook.Candidate15PassbookLayout;
import org.apache.fineract.portfolio.savings.passbook.Candidate15PassbookLayout.PassbookPrintRejectedException;
import org.apache.fineract.portfolio.savings.passbook.SavingsMovementSlipRules;
import org.apache.fineract.portfolio.savings.passbook.SavingsPassbookEventType;
import org.apache.fineract.portfolio.savings.passbook.SavingsPassbookStatus;
import org.apache.fineract.portfolio.savings.passbook.SpanishCurrencyWords;
import org.apache.fineract.portfolio.savings.passbook.data.PassbookPrintPlanData;
import org.apache.fineract.portfolio.savings.passbook.data.SavingsMovementSlipData;
import org.apache.fineract.portfolio.savings.passbook.data.SavingsPassbookData;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbook;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookEvent;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookEventRepository;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookLine;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookLineRepository;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookRepository;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsWithdrawalParty;
import org.apache.fineract.portfolio.savingsaccountparty.domain.SavingsWithdrawalPartyRepository;
import org.apache.fineract.useradministration.domain.AppUser;
import org.apache.fineract.useradministration.domain.AppUserRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class SavingsPassbookReadPlatformService {

    private static final ZoneId EL_SALVADOR = ZoneId.of("America/El_Salvador");
    private static final DateTimeFormatter GENERATED = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final DateTimeFormatter TRANSACTION_DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private final PlatformSecurityContext context;
    private final JdbcTemplate jdbcTemplate;
    private final SavingsAccountRepository savingsAccountRepository;
    private final SavingsAccountTransactionRepository transactionRepository;
    private final SavingsPassbookRepository passbookRepository;
    private final SavingsPassbookEventRepository eventRepository;
    private final SavingsPassbookLineRepository lineRepository;
    private final SavingsPassbookWritePlatformService writePlatformService;
    private final SavingsWithdrawalPartyRepository withdrawalPartyRepository;
    private final NoteRepository noteRepository;
    private final AppUserRepository appUserRepository;

    @Transactional(readOnly = true)
    public Map<String, Object> template(final Long accountId) {
        final SavingsAccount account = visibleAccount(accountId);
        final boolean enabled = account.savingsProduct() != null && account.savingsProduct().isPassbookEnabled();
        final Map<String, Object> data = new HashMap<>();
        data.put("passbookEnabled", enabled);
        data.put("importPolicy", "savings-passbooks-append-only-v1");
        data.put("eligible",
                enabled && account.getClient() != null && account.isActive() && account.getAccountType() == AccountType.INDIVIDUAL
                        && Integer.valueOf(DepositAccountType.SAVINGS_DEPOSIT.getValue()).equals(account.getDepositType()));
        data.put("layoutProfileVersion", Candidate15PassbookLayout.PROFILE);
        data.put("linesPerPage", Candidate15PassbookLayout.LINES_PER_PAGE);
        data.put("statuses", List.of("INACTIVE", "LOST", "DAMAGED", "CANCELLED", "REPLACED", "FULL"));
        return data;
    }

    @Transactional(readOnly = true)
    public List<SavingsPassbookData> list(final Long accountId) {
        visibleAccount(accountId);
        return this.passbookRepository.findBySavingsAccountIdOrderByIdAsc(accountId).stream().map(book -> toData(book, false)).toList();
    }

    @Transactional(readOnly = true)
    public SavingsPassbookData retrieve(final Long accountId, final Long passbookId) {
        return toData(visibleBook(accountId, passbookId), true);
    }

    @Transactional(readOnly = true)
    public SavingsPassbookData findByNumber(final String passbookNumber) {
        final SavingsPassbook book = this.passbookRepository.findByPassbookNumber(passbookNumber).orElseThrow(
                () -> new GeneralPlatformDomainRuleException("error.msg.savings.passbook.not.found", "Passbook was not found."));
        visibleAccount(book.getSavingsAccountId());
        return toData(book, true);
    }

    @Transactional(readOnly = true)
    public PassbookPrintPlanData preview(final Long accountId, final Long passbookId, final Integer requestedPage,
            final Integer requestedLine) {
        final SavingsPassbook book = visibleBook(accountId, passbookId);
        final int page = book.cursorInitialized() ? book.getNextPageNumber() : requestedPage == null ? 1 : requestedPage;
        final int line = book.cursorInitialized() ? book.getNextLineInPage() : requestedLine == null ? 1 : requestedLine;
        if (page < 1 || line < 1 || line > Candidate15PassbookLayout.LINES_PER_PAGE) {
            throw new GeneralPlatformDomainRuleException("error.msg.savings.passbook.line.invalid",
                    "The booklet line must be from 1 to 20 and the page must be 1 or greater.");
        }
        final List<SavingsAccountTransaction> planned = book.status() == SavingsPassbookStatus.ACTIVE
                ? this.writePlatformService.plan(book, page, line)
                : List.of();
        final List<PassbookPrintPlanData.Row> rows = new ArrayList<>();
        int cursor = line;
        Integer nextPage = page;
        Integer nextLine = line;
        for (final SavingsAccountTransaction transaction : planned) {
            rows.add(row(transaction, page, cursor));
            cursor++;
        }
        if (!rows.isEmpty()) {
            final int[] advanced = Candidate15PassbookLayout.advance(page, line, rows.size());
            nextPage = advanced[0];
            nextLine = advanced[1];
        }
        return new PassbookPrintPlanData(Candidate15PassbookLayout.HEADER_BLANK_ROWS, page, line, nextPage, nextLine,
                book.getLayoutProfileVersion() == null ? Candidate15PassbookLayout.PROFILE : book.getLayoutProfileVersion(),
                book.getVersion(), book.cursorInitialized(), rows);
    }

    @Transactional(readOnly = true)
    public SavingsMovementSlipData movementSlip(final Long accountId, final Long transactionId) {
        final SavingsAccount account = visibleAccount(accountId);
        final SavingsAccountTransaction transaction = this.transactionRepository.findOneByIdAndSavingsAccountId(transactionId, accountId);
        if (transaction == null) {
            throw new GeneralPlatformDomainRuleException("error.msg.savings.passbook.transaction.missing",
                    "The transaction does not belong to this savings account.");
        }
        final boolean reversal = transaction.isReversalTransaction();
        final boolean credit = reversal ? !transaction.getTransactionType().isCredit() : transaction.getTransactionType().isCredit();
        final BigDecimal amount = transaction.getAmount();
        final BigDecimal running = transaction.getRunningBalance() == null ? BigDecimal.ZERO : transaction.getRunningBalance();
        final BigDecimal previous = SavingsMovementSlipRules.previousBalance(credit, running, amount);
        final PaymentDetail payment = transaction.getPaymentDetail();
        final String checkNumber = payment == null ? null : StringUtils.trimToNull(payment.getCheckNumber());
        final boolean cheque = checkNumber != null;
        final SavingsWithdrawalParty party = this.withdrawalPartyRepository.findBySavingsTransactionId(transactionId).orElse(null);
        final boolean withdrawal = transaction.getTransactionType().isWithdrawal();
        final List<Note> notes = this.noteRepository.findBySavingsTransactionId(transactionId);
        final String note = notes.isEmpty() ? null : StringUtils.trimToNull(notes.get(0).getNote());
        final String username = transaction.getCreatedBy().flatMap(this.appUserRepository::findById).map(AppUser::getDisplayName)
                .orElse(null);
        final String officeName = account.getClient().getOffice().getName();
        final boolean partyPresent = party != null;
        final boolean accountOwner = partyPresent && "CLIENT".equals(party.getPartyType());
        return new SavingsMovementSlipData(transaction.getId(), account.getAccountNumber(), account.getClient().getDisplayName(),
                account.savingsProduct() == null ? null : account.savingsProduct().getName(), officeName, username,
                TRANSACTION_DATE.format(transaction.getTransactionDate()), GENERATED.format(LocalDateTime.now(EL_SALVADOR)), amount,
                SpanishCurrencyWords.dollars(amount), previous, running,
                payment == null ? null : StringUtils.trimToNull(payment.getReceiptNumber()), checkNumber,
                payment == null || payment.getPaymentType() == null ? null : payment.getPaymentType().getName(), note, withdrawal,
                accountOwner, party == null ? null : party.getDisplayName(), party == null ? null : party.getIdentification(),
                cheque ? BigDecimal.ZERO : amount, cheque ? amount : BigDecimal.ZERO, transaction.getTransactionType().name(),
                SavingsMovementSlipRules.receiptRole(withdrawal, partyPresent, accountOwner),
                SavingsMovementSlipRules.showReceiptExtraPerson(withdrawal, partyPresent, accountOwner),
                SavingsMovementSlipRules.showCertificationPerson(withdrawal));
    }

    private PassbookPrintPlanData.Row row(final SavingsAccountTransaction transaction, final int page, final int line) {
        final boolean reversal = transaction.isReversalTransaction();
        final int type = transaction.getTransactionType().getValue();
        final boolean withdrawal = Candidate15PassbookLayout.isWithdrawalFormat(type, reversal);
        final BigDecimal amount = transaction.getAmount();
        final BigDecimal balance = transaction.getRunningBalance() == null ? BigDecimal.ZERO : transaction.getRunningBalance();
        final boolean credit = reversal ? !transaction.getTransactionType().isCredit() : transaction.getTransactionType().isCredit();
        String rendered = "";
        try {
            rendered = Candidate15PassbookLayout.renderLine(transaction.getTransactionDate(),
                    Candidate15PassbookLayout.abbreviationFor(type, reversal), withdrawal, amount, balance);
        } catch (final PassbookPrintRejectedException ex) {
            rendered = ex.getMessage();
        }
        return new PassbookPrintPlanData.Row(transaction.getId(), page, line, rendered, credit ? null : amount, credit ? amount : null,
                balance, reversal);
    }

    private SavingsPassbookData toData(final SavingsPassbook book, final boolean withHistory) {
        final SavingsAccount account = this.savingsAccountRepository.findById(book.getSavingsAccountId()).orElseThrow();
        final List<SavingsPassbookData.Event> events = withHistory
                ? this.eventRepository.findByPassbookIdOrderByIdAsc(book.getId()).stream().map(this::event).toList()
                : List.of();
        final List<SavingsPassbookData.Line> lines = withHistory
                ? this.lineRepository.findByPassbookIdOrderByPageNumberAscLineInPageAsc(book.getId()).stream().map(this::line).toList()
                : List.of();
        return new SavingsPassbookData(book.getId(), book.getSavingsAccountId(), account.getAccountNumber(),
                account.savingsProduct() == null ? null : account.savingsProduct().getName(), book.getPassbookNumber(),
                book.status().name(), book.getAssignedDate(), book.getIssuedOfficeId(), book.getNextPageNumber(), book.getNextLineInPage(),
                book.getLayoutProfileVersion(), book.getReplacesPassbookId(),
                book.getSourcePrintLine() == null ? null : book.getSourcePrintLine().toPlainString(), book.getSourceStatusRaw(),
                book.getSourceTypeRaw(), book.getVersion(), book.cursorInitialized(),
                book.status() == SavingsPassbookStatus.ACTIVE ? this.writePlatformService.countUnprinted(book) : 0, events, lines);
    }

    private SavingsPassbookData.Event event(final SavingsPassbookEvent event) {
        return new SavingsPassbookData.Event(event.getId(), SavingsPassbookEventType.fromInt(event.getEventTypeEnum()).name(),
                event.getEffectiveDate(), nameOf(event.getPriorStatusEnum()), nameOf(event.getNewStatusEnum()), event.getPriorPageNumber(),
                event.getNewPageNumber(), event.getPriorLineInPage(), event.getNewLineInPage(), event.getReasonText(),
                event.getRelatedPassbookId());
    }

    private SavingsPassbookData.Line line(final SavingsPassbookLine line) {
        return new SavingsPassbookData.Line(line.getId(), line.getSavingsTransactionId(), line.getPageNumber(), line.getLineInPage(),
                line.getRenderedTextSnapshot(), line.getTransactionDateSnapshot(), line.getDebitSnapshot(), line.getCreditSnapshot(),
                line.getBalanceSnapshot());
    }

    private SavingsPassbook visibleBook(final Long accountId, final Long passbookId) {
        visibleAccount(accountId);
        final SavingsPassbook book = this.passbookRepository.findById(passbookId).orElseThrow(
                () -> new GeneralPlatformDomainRuleException("error.msg.savings.passbook.not.found", "Passbook was not found."));
        if (!book.getSavingsAccountId().equals(accountId)) {
            throw new GeneralPlatformDomainRuleException("error.msg.savings.passbook.account.mismatch",
                    "The passbook does not belong to this savings account.");
        }
        return book;
    }

    private SavingsAccount visibleAccount(final Long accountId) {
        final AppUser user = this.context.authenticatedUser();
        final SavingsAccount account = this.savingsAccountRepository.findById(accountId)
                .orElseThrow(() -> new SavingsAccountNotFoundException(accountId));
        final Integer count = this.jdbcTemplate.queryForObject(
                "select count(1) from m_savings_account sa join m_client c on c.id = sa.client_id join m_office o on o.id = c.office_id "
                        + "where sa.id = ? and o.hierarchy like ?",
                Integer.class, accountId, user.getOffice().getHierarchy() + "%");
        if (count == null || count == 0) {
            throw new GeneralPlatformDomainRuleException("error.msg.savings.passbook.office.forbidden",
                    "The savings account is outside the current office hierarchy.");
        }
        return account;
    }

    private static String nameOf(final Integer status) {
        return status == null ? null : SavingsPassbookStatus.fromInt(status).name();
    }
}
