package org.apache.fineract.portfolio.savings.passbook.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.accountdetails.domain.AccountType;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransactionRepository;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountNotFoundException;
import org.apache.fineract.portfolio.savings.passbook.Candidate15PassbookLayout;
import org.apache.fineract.portfolio.savings.passbook.Candidate15PassbookLayout.PassbookPrintRejectedException;
import org.apache.fineract.portfolio.savings.passbook.SavingsPassbookEventType;
import org.apache.fineract.portfolio.savings.passbook.SavingsPassbookStatus;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbook;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookEvent;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookEventRepository;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookLine;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookLineRepository;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookRepository;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class SavingsPassbookWritePlatformService {

    private static final Pattern NUMBER = Pattern.compile("^[0-9]{3}$");

    private final PlatformSecurityContext context;
    private final SavingsAccountRepository savingsAccountRepository;
    private final SavingsAccountTransactionRepository transactionRepository;
    private final SavingsPassbookRepository passbookRepository;
    private final SavingsPassbookEventRepository eventRepository;
    private final SavingsPassbookLineRepository lineRepository;
    private final JdbcTemplate jdbcTemplate;

    private static String nullableSourceString(final JsonCommand command, final String name) {
        // The ordinary string accessor converts JSON null into an empty string.
        // Import provenance must preserve that distinction exactly.
        final JsonElement value = command.jsonElement(name);
        return value == null || value.isJsonNull() ? null : StringUtils.trim(value.getAsString());
    }

    /** Import immutable Arissto instrument provenance without issuing numbers or printing financial history. */
    @Transactional
    public CommandProcessingResult importPassbook(final JsonCommand command) {
        final AppUser user = this.context.authenticatedUser();
        final String key = requiredKey(command);
        final String sourceId = StringUtils.trimToNull(command.stringValueOfParameterNamed("sourceExternalId"));
        if (sourceId == null || sourceId.length() > 100
                || !sourceId.matches("AHO_LIBRETA\\|[A-Za-z0-9_-]+\\|[A-Za-z0-9_-]+\\|[A-Za-z0-9_-]+")) {
            reject("passbook.source.invalid", "An exact composite Arissto passbook identity is required.");
        }
        assertVisible(command.getSavingsId(), user);
        final String number = requiredNumber(command);
        final String rawStatus = nullableSourceString(command, "sourceStatusRaw");
        final String rawType = nullableSourceString(command, "sourceTypeRaw");
        final String closeId = nullableSourceString(command, "sourceDailyCloseId");
        final BigDecimal sourceLine = command.bigDecimalValueOfParameterNamed("sourcePrintLine");
        final LocalDate assigned = command.localDateValueOfParameterNamed("assignedDate");
        final SavingsPassbookStatus status;
        if ("1".equals(rawStatus)) {
            status = SavingsPassbookStatus.ACTIVE;
        } else if ("0".equals(rawStatus)) {
            status = SavingsPassbookStatus.INACTIVE;
        } else if (StringUtils.isEmpty(rawStatus)) {
            status = SavingsPassbookStatus.MIGRATED_UNKNOWN;
        } else {
            reject("passbook.source.status.invalid", "The source passbook status is unsupported.");
            return null;
        }
        if (StringUtils.length(rawType) > 10 || StringUtils.length(closeId) > 12
                || (sourceLine != null && (sourceLine.stripTrailingZeros().scale() > 0 || sourceLine.precision() > 18))) {
            reject("passbook.source.invalid", "Source provenance exceeds its storage contract.");
        }
        final SavingsPassbook existing = this.passbookRepository.findBySourceExternalId(sourceId).orElse(null);
        if (existing != null) {
            // Native replacement, closure and printing after import remain untouched on recovery/re-sync.
            final boolean sameLine = existing.getSourcePrintLine() == null ? sourceLine == null
                    : sourceLine != null && existing.getSourcePrintLine().compareTo(sourceLine) == 0;
            if (!Objects.equals(existing.getSavingsAccountId(), command.getSavingsId())
                    || !Objects.equals(existing.getPassbookNumber(), number) || !Objects.equals(existing.getAssignedDate(), assigned)
                    || !Objects.equals(existing.getSourceStatusRaw(), rawStatus) || !Objects.equals(existing.getSourceTypeRaw(), rawType)
                    || !Objects.equals(existing.getSourceDailyCloseId(), closeId) || !sameLine) {
                reject("passbook.import.conflict", "An imported passbook cannot be overwritten by changed source data.");
            }
            return CommandProcessingResult.resourceResult(existing.getId());
        }
        if (existingEvent(SavingsPassbookEventType.IMPORT, key) != null) {
            reject("passbook.import.idempotency.conflict", "The import key is already bound to another passbook.");
        }
        final SavingsAccount account = this.savingsAccountRepository.findById(command.getSavingsId())
                .orElseThrow(() -> new SavingsAccountNotFoundException(command.getSavingsId()));
        if (account.getClient() == null || account.getAccountType() != AccountType.INDIVIDUAL
                || !Integer.valueOf(DepositAccountType.SAVINGS_DEPOSIT.getValue()).equals(account.getDepositType())
                || account.savingsProduct() == null || !account.savingsProduct().isPassbookEnabled()
                || !"4V1".equals(account.savingsProduct().getNumberingCode())) {
            reject("passbook.account.ineligible", "Import requires an individual, passbook-enabled Credesal Vista account.");
        }
        if (status == SavingsPassbookStatus.ACTIVE && (!account.isActive()
                || this.passbookRepository.findBySavingsAccountIdAndStatusEnum(account.getId(), status.getValue()).isPresent())) {
            reject("passbook.active.conflict", "An active import needs an active account without another active booklet.");
        }
        if (this.passbookRepository.findByPassbookNumber(number).isPresent()) {
            reject("passbook.number.duplicate", "The passbook number is already in use.");
        }
        final SavingsPassbook book = new SavingsPassbook();
        book.setSavingsAccountId(account.getId());
        book.setPassbookNumber(number);
        book.setStatusEnum(status.getValue());
        book.setActiveSavingsAccountId(status == SavingsPassbookStatus.ACTIVE ? account.getId() : null);
        book.setAssignedDate(assigned);
        book.setSourceExternalId(sourceId);
        book.setSourceStatusRaw(rawStatus);
        book.setSourceTypeRaw(rawType);
        book.setSourcePrintLine(sourceLine);
        book.setSourceDailyCloseId(closeId);
        // Unknown legacy issuer, native cursor/profile and replacement chronology deliberately remain NULL.
        this.passbookRepository.saveAndFlush(book);
        final SavingsPassbookEvent event = SavingsPassbookEvent.of(book, SavingsPassbookEventType.IMPORT,
                assigned == null ? DateUtils.getBusinessLocalDate() : assigned, user.getId(), user.getOffice().getId(), key);
        event.setPriorStatusEnum(null);
        event.setNewStatusEnum(status.getValue());
        event.setReasonCode("ARISSTO_IMPORT");
        this.eventRepository.saveAndFlush(event);
        return CommandProcessingResult.resourceResult(book.getId());
    }

    @Transactional
    public CommandProcessingResult issue(final JsonCommand command) {
        final AppUser user = this.context.authenticatedUser();
        final String key = requiredKey(command);
        final SavingsPassbookEvent existing = existingEvent(SavingsPassbookEventType.ISSUE, key);
        if (existing != null) {
            return CommandProcessingResult.resourceResult(existing.getPassbookId());
        }
        final SavingsAccount account = eligibleAccount(command.getSavingsId(), user);
        final String number = requiredNumber(command);
        if (this.passbookRepository.findByPassbookNumber(number).isPresent()) {
            reject("passbook.number.duplicate", "Passbook number " + number + " is already in use.");
        }
        if (this.passbookRepository.findBySavingsAccountIdAndStatusEnum(account.getId(), SavingsPassbookStatus.ACTIVE.getValue())
                .isPresent()) {
            reject("passbook.active.exists", "This account already has an active passbook.");
        }
        final LocalDate assigned = command.localDateValueOfParameterNamed("assignedDate");
        if (assigned == null) {
            reject("passbook.assignedDate.required", "Assignment date is required.");
        }
        if (account.getActivationDate() != null && assigned.isBefore(account.getActivationDate())) {
            reject("passbook.assignedDate.before.activation", "A passbook cannot be issued before the account activation date.");
        }
        final SavingsPassbook book = new SavingsPassbook();
        book.setSavingsAccountId(account.getId());
        book.setPassbookNumber(number);
        book.setAssignedDate(assigned);
        book.setIssuedOfficeId(account.getClient().getOffice().getId());
        book.setIssuedById(user.getId());
        book.activateFor(account.getId());
        this.passbookRepository.saveAndFlush(book);
        final SavingsPassbookEvent event = SavingsPassbookEvent.of(book, SavingsPassbookEventType.ISSUE, assigned, user.getId(),
                user.getOffice().getId(), key);
        event.setNewStatusEnum(SavingsPassbookStatus.ACTIVE.getValue());
        this.eventRepository.save(event);
        return CommandProcessingResult.resourceResult(book.getId());
    }

    @Transactional
    public CommandProcessingResult replace(final JsonCommand command) {
        return terminalizeAndMaybeIssue(command, SavingsPassbookEventType.REPLACE);
    }

    @Transactional
    public CommandProcessingResult markFull(final JsonCommand command) {
        final AppUser user = this.context.authenticatedUser();
        final String key = requiredKey(command);
        final SavingsPassbookEvent existing = existingEvent(SavingsPassbookEventType.MARK_FULL, key);
        if (existing != null) {
            return CommandProcessingResult.resourceResult(existing.getPassbookId());
        }
        final SavingsPassbook book = lockedActive(command, user);
        requireReason(command);
        final SavingsPassbookEvent event = SavingsPassbookEvent.of(book, SavingsPassbookEventType.MARK_FULL,
                DateUtils.getBusinessLocalDate(), user.getId(), user.getOffice().getId(), key);
        book.closeAs(SavingsPassbookStatus.FULL, event.getEffectiveDate(), user.getId());
        event.setNewStatusEnum(book.getStatusEnum());
        event.setReasonCode("FULL");
        event.setReasonText(command.stringValueOfParameterNamed("reason"));
        this.passbookRepository.save(book);
        this.eventRepository.save(event);
        return CommandProcessingResult.resourceResult(book.getId());
    }

    @Transactional
    public CommandProcessingResult deactivate(final JsonCommand command) {
        final AppUser user = this.context.authenticatedUser();
        final String key = requiredKey(command);
        final SavingsPassbook book = lockedActive(command, user);
        final SavingsPassbookStatus status = statusNamed(command.stringValueOfParameterNamed("status"));
        if (status != SavingsPassbookStatus.INACTIVE && status != SavingsPassbookStatus.LOST && status != SavingsPassbookStatus.DAMAGED
                && status != SavingsPassbookStatus.CANCELLED) {
            reject("passbook.status.invalid", "Deactivate accepts inactive, lost, damaged, or cancelled.");
        }
        requireReason(command);
        final SavingsPassbookEventType type = switch (status) {
            case LOST -> SavingsPassbookEventType.MARK_LOST;
            case DAMAGED -> SavingsPassbookEventType.MARK_DAMAGED;
            default -> SavingsPassbookEventType.DEACTIVATE;
        };
        final SavingsPassbookEvent replay = existingEvent(type, key);
        if (replay != null) {
            return CommandProcessingResult.resourceResult(replay.getPassbookId());
        }
        final SavingsPassbookEvent event = SavingsPassbookEvent.of(book, type, DateUtils.getBusinessLocalDate(), user.getId(),
                user.getOffice().getId(), key);
        book.closeAs(status, event.getEffectiveDate(), user.getId());
        event.setNewStatusEnum(book.getStatusEnum());
        event.setReasonCode(status.name());
        event.setReasonText(command.stringValueOfParameterNamed("reason"));
        this.passbookRepository.save(book);
        this.eventRepository.save(event);
        return CommandProcessingResult.resourceResult(book.getId());
    }

    @Transactional
    public CommandProcessingResult correctCursor(final JsonCommand command) {
        final AppUser user = this.context.authenticatedUser();
        final String key = requiredKey(command);
        final SavingsPassbookEvent existing = existingEvent(SavingsPassbookEventType.CORRECT_CURSOR, key);
        if (existing != null) {
            return CommandProcessingResult.resourceResult(existing.getPassbookId());
        }
        final SavingsPassbook book = lockedActive(command, user);
        requireReason(command);
        final int page = requiredPositive(command, "pageNumber");
        final int line = requiredLine(command, "lineInPage");
        if (this.lineRepository.existsByPassbookIdAndPageNumberAndLineInPage(book.getId(), page, line)) {
            reject("passbook.cursor.occupied", "That page and line already has a committed transaction.");
        }
        final SavingsPassbookEvent event = SavingsPassbookEvent.of(book, SavingsPassbookEventType.CORRECT_CURSOR,
                DateUtils.getBusinessLocalDate(), user.getId(), user.getOffice().getId(), key);
        book.setNextPageNumber(page);
        book.setNextLineInPage(line);
        event.setNewPageNumber(page);
        event.setNewLineInPage(line);
        event.setNewStatusEnum(book.getStatusEnum());
        event.setReasonCode("CORRECT_CURSOR");
        event.setReasonText(command.stringValueOfParameterNamed("reason"));
        this.passbookRepository.save(book);
        this.eventRepository.save(event);
        return CommandProcessingResult.resourceResult(book.getId());
    }

    @Transactional
    public CommandProcessingResult commitPrint(final JsonCommand command) {
        final AppUser user = this.context.authenticatedUser();
        final String key = requiredKey(command);
        final SavingsPassbookEvent existing = existingEvent(SavingsPassbookEventType.PRINT, key);
        if (existing != null) {
            return CommandProcessingResult.resourceResult(existing.getPassbookId());
        }
        final SavingsPassbook book = lockedActive(command, user);
        final int page;
        final int line;
        if (!book.cursorInitialized()) {
            page = requiredPositive(command, "startPage");
            line = requiredLine(command, "startLine");
        } else {
            page = book.getNextPageNumber();
            line = book.getNextLineInPage();
            if (command.parameterExists("startPage") || command.parameterExists("startLine")) {
                final Integer requestedPage = command.integerValueOfParameterNamed("startPage");
                final Integer requestedLine = command.integerValueOfParameterNamed("startLine");
                if ((requestedPage != null && requestedPage != page) || (requestedLine != null && requestedLine != line)) {
                    reject("passbook.cursor.mismatch", "The print must start at the stored cursor.");
                }
            }
        }
        final List<SavingsAccountTransaction> planned = plan(book, page, line);
        if (planned.isEmpty()) {
            reject("passbook.print.empty", "There are no transactions to print on this page.");
        }
        final List<Long> requested = transactionIds(command);
        final List<Long> plannedIds = planned.stream().map(SavingsAccountTransaction::getId).toList();
        if (!plannedIds.equals(requested)) {
            reject("passbook.print.plan.mismatch", "The confirmed transactions do not match the current page plan.");
        }
        book.pinProfile();
        if (!Candidate15PassbookLayout.PROFILE.equals(book.getLayoutProfileVersion())) {
            reject("passbook.profile.mismatch", "This passbook is pinned to a different layout profile.");
        }
        final SavingsPassbookEvent event = SavingsPassbookEvent.of(book, SavingsPassbookEventType.PRINT, DateUtils.getBusinessLocalDate(),
                user.getId(), user.getOffice().getId(), key);
        this.eventRepository.saveAndFlush(event);
        int cursorLine = line;
        final LocalDateTime now = LocalDateTime.now();
        for (final SavingsAccountTransaction transaction : planned) {
            this.lineRepository.save(lineFor(book, event, transaction, page, cursorLine, user.getId(), now));
            cursorLine++;
        }
        final int[] next = Candidate15PassbookLayout.advance(page, line, planned.size());
        book.setNextPageNumber(next[0]);
        book.setNextLineInPage(next[1]);
        event.setNewPageNumber(book.getNextPageNumber());
        event.setNewLineInPage(book.getNextLineInPage());
        event.setNewStatusEnum(book.getStatusEnum());
        event.setLayoutProfileVersion(book.getLayoutProfileVersion());
        this.passbookRepository.save(book);
        this.eventRepository.save(event);
        return CommandProcessingResult.resourceResult(book.getId());
    }

    @Transactional
    public void cancelActiveOnAccountClose(final Long savingsId, final AppUser user) {
        final SavingsPassbook book = this.passbookRepository
                .findBySavingsAccountIdAndStatusEnum(savingsId, SavingsPassbookStatus.ACTIVE.getValue()).orElse(null);
        if (book == null) {
            return;
        }
        final SavingsPassbook locked = this.passbookRepository.findByIdForUpdate(book.getId()).orElse(book);
        if (locked.status() != SavingsPassbookStatus.ACTIVE) {
            return;
        }
        final String key = "account-close:" + savingsId + ":" + locked.getId();
        if (existingEvent(SavingsPassbookEventType.CANCEL_ON_ACCOUNT_CLOSE, key) != null) {
            return;
        }
        final SavingsPassbookEvent event = SavingsPassbookEvent.of(locked, SavingsPassbookEventType.CANCEL_ON_ACCOUNT_CLOSE,
                DateUtils.getBusinessLocalDate(), user.getId(), user.getOffice().getId(), key);
        locked.closeAs(SavingsPassbookStatus.CANCELLED, event.getEffectiveDate(), user.getId());
        event.setNewStatusEnum(locked.getStatusEnum());
        event.setReasonCode("CANCEL_ON_ACCOUNT_CLOSE");
        this.passbookRepository.save(locked);
        this.eventRepository.save(event);
    }

    private CommandProcessingResult terminalizeAndMaybeIssue(final JsonCommand command, final SavingsPassbookEventType type) {
        final AppUser user = this.context.authenticatedUser();
        final String key = requiredKey(command);
        final SavingsPassbookEvent existing = existingEvent(type, key);
        if (existing != null) {
            return CommandProcessingResult
                    .resourceResult(existing.getRelatedPassbookId() == null ? existing.getPassbookId() : existing.getRelatedPassbookId());
        }
        final SavingsPassbook book = lockedActive(command, user);
        requireReason(command);
        final SavingsPassbookStatus closeStatus = statusNamed(command.stringValueOfParameterNamed("status"));
        if (closeStatus != SavingsPassbookStatus.REPLACED && closeStatus != SavingsPassbookStatus.LOST
                && closeStatus != SavingsPassbookStatus.DAMAGED && closeStatus != SavingsPassbookStatus.FULL) {
            reject("passbook.replace.status.invalid", "Replace closes the book as replaced, lost, damaged, or full.");
        }
        final String number = requiredNumber(command);
        if (this.passbookRepository.findByPassbookNumber(number).isPresent()) {
            reject("passbook.number.duplicate", "Passbook number " + number + " is already in use.");
        }
        final LocalDate today = DateUtils.getBusinessLocalDate();
        final SavingsPassbookEvent event = SavingsPassbookEvent.of(book, type, today, user.getId(), user.getOffice().getId(), key);
        book.closeAs(closeStatus, today, user.getId());
        event.setNewStatusEnum(book.getStatusEnum());
        event.setReasonCode(closeStatus.name());
        event.setReasonText(command.stringValueOfParameterNamed("reason"));
        final SavingsPassbook replacement = new SavingsPassbook();
        replacement.setSavingsAccountId(book.getSavingsAccountId());
        replacement.setPassbookNumber(number);
        replacement.setAssignedDate(today);
        replacement.setIssuedOfficeId(book.getIssuedOfficeId());
        replacement.setIssuedById(user.getId());
        replacement.setReplacesPassbookId(book.getId());
        replacement.activateFor(book.getSavingsAccountId());
        this.passbookRepository.saveAndFlush(book);
        this.passbookRepository.saveAndFlush(replacement);
        event.setRelatedPassbookId(replacement.getId());
        this.eventRepository.save(event);
        final SavingsPassbookEvent issued = SavingsPassbookEvent.of(replacement, SavingsPassbookEventType.ISSUE, today, user.getId(),
                user.getOffice().getId(), key + ":replacement");
        issued.setNewStatusEnum(SavingsPassbookStatus.ACTIVE.getValue());
        issued.setRelatedPassbookId(book.getId());
        this.eventRepository.save(issued);
        return CommandProcessingResult.resourceResult(replacement.getId());
    }

    public int countUnprinted(final SavingsPassbook book) {
        final Set<Long> printed = new HashSet<>(this.lineRepository.findPrintedTransactionIds(book.getSavingsAccountId()));
        final LocalDate lastPrinted = this.lineRepository.findLastPrintedDate(book.getId());
        int count = 0;
        for (final SavingsAccountTransaction transaction : this.transactionRepository
                .findOrderedBySavingsAccountId(book.getSavingsAccountId())) {
            if (!printable(transaction) || printed.contains(transaction.getId())) {
                continue;
            }
            if (lastPrinted != null && transaction.getTransactionDate().isBefore(lastPrinted)) {
                continue;
            }
            count++;
        }
        return count;
    }

    public List<SavingsAccountTransaction> plan(final SavingsPassbook book, final int page, final int line) {
        if (page < 1) {
            reject("passbook.page.invalid", "Page must be 1 or greater.");
        }
        final Set<Long> printed = new HashSet<>(this.lineRepository.findPrintedTransactionIds(book.getSavingsAccountId()));
        final LocalDate lastPrinted = this.lineRepository.findLastPrintedDate(book.getId());
        final List<SavingsAccountTransaction> selected = new ArrayList<>();
        final int capacity = Candidate15PassbookLayout.LINES_PER_PAGE - line + 1;
        for (final SavingsAccountTransaction transaction : this.transactionRepository
                .findOrderedBySavingsAccountId(book.getSavingsAccountId())) {
            if (!printable(transaction) || printed.contains(transaction.getId())) {
                continue;
            }
            if (lastPrinted != null && transaction.getTransactionDate().isBefore(lastPrinted)) {
                continue;
            }
            selected.add(transaction);
            if (selected.size() == capacity) {
                break;
            }
        }
        return selected;
    }

    private SavingsPassbookLine lineFor(final SavingsPassbook book, final SavingsPassbookEvent event,
            final SavingsAccountTransaction transaction, final int page, final int line, final Long userId, final LocalDateTime now) {
        final boolean reversal = transaction.isReversalTransaction();
        final int type = transaction.getTransactionType().getValue();
        final boolean withdrawal = Candidate15PassbookLayout.isWithdrawalFormat(type, reversal);
        final BigDecimal amount = transaction.getAmount();
        final BigDecimal balance = transaction.getRunningBalance() == null ? BigDecimal.ZERO : transaction.getRunningBalance();
        final String abbreviation = Candidate15PassbookLayout.abbreviationFor(type, reversal);
        final String rendered;
        try {
            rendered = Candidate15PassbookLayout.renderLine(transaction.getTransactionDate(), abbreviation, withdrawal, amount, balance);
        } catch (final PassbookPrintRejectedException ex) {
            throw new GeneralPlatformDomainRuleException("error.msg.savings.passbook.print.rejected", ex.getMessage());
        }
        if (event.getId() == null) {
            this.eventRepository.saveAndFlush(event);
        }
        final SavingsPassbookLine row = new SavingsPassbookLine();
        row.setPassbookId(book.getId());
        row.setEventId(event.getId());
        row.setEntryTypeEnum(SavingsPassbookLine.TRANSACTION);
        row.setSavingsTransactionId(transaction.getId());
        row.setPageNumber(page);
        row.setLineInPage(line);
        row.setLayoutProfileVersion(book.getLayoutProfileVersion());
        row.setRenderedTextSnapshot(rendered);
        row.setTransactionDateSnapshot(transaction.getTransactionDate());
        row.setDescriptionSnapshot(abbreviation);
        final boolean credit = reversal ? !transaction.getTransactionType().isCredit() : transaction.getTransactionType().isCredit();
        row.setCreditSnapshot(credit ? amount : null);
        row.setDebitSnapshot(credit ? null : amount);
        row.setBalanceSnapshot(balance);
        row.setPrintedAt(now);
        row.setPrintedById(userId);
        return row;
    }

    static boolean printable(final SavingsAccountTransaction transaction) {
        if (transaction.isReversed() && !transaction.isReversalTransaction()) {
            return false;
        }
        final int type = transaction.getTransactionType().getValue();
        return type == 1 || type == 2 || type == 3 || type == 18;
    }

    private SavingsPassbook lockedActive(final JsonCommand command, final AppUser user) {
        assertVisible(command.getSavingsId(), user);
        final SavingsPassbook book = this.passbookRepository.findByIdForUpdate(command.entityId()).orElseThrow(
                () -> new GeneralPlatformDomainRuleException("error.msg.savings.passbook.not.found", "Passbook was not found."));
        if (!book.getSavingsAccountId().equals(command.getSavingsId())) {
            reject("passbook.account.mismatch", "The passbook does not belong to this savings account.");
        }
        if (book.status() != SavingsPassbookStatus.ACTIVE) {
            reject("passbook.not.active", "Only an active passbook can be changed.");
        }
        if (command.parameterExists("version") && command.integerValueOfParameterNamed("version") != null
                && !Objects.equals(command.integerValueOfParameterNamed("version"), book.getVersion())) {
            reject("passbook.version.stale", "The passbook was changed. Reload it and try again.");
        }
        return book;
    }

    private SavingsAccount eligibleAccount(final Long savingsId, final AppUser user) {
        final SavingsAccount account = this.savingsAccountRepository.findById(savingsId)
                .orElseThrow(() -> new SavingsAccountNotFoundException(savingsId));
        assertVisible(savingsId, user);
        if (account.getClient() == null || account.getAccountType() == null || !account.getAccountType().isIndividualAccount()) {
            reject("passbook.account.ineligible", "A passbook can only be issued for an individual client savings account.");
        }
        if (account.getDepositType() == null || account.getDepositType() != DepositAccountType.SAVINGS_DEPOSIT.getValue()) {
            reject("passbook.account.ineligible", "A passbook cannot be issued for a fixed deposit.");
        }
        if (!account.isActive()) {
            reject("passbook.account.inactive", "A passbook can only be issued for an active savings account.");
        }
        if (account.savingsProduct() == null || !account.savingsProduct().isPassbookEnabled()) {
            reject("passbook.product.disabled", "This savings product does not use passbooks.");
        }
        return account;
    }

    private void assertVisible(final Long savingsId, final AppUser user) {
        final String hierarchy = user.getOffice().getHierarchy() + "%";
        final Integer count = this.jdbcTemplate.queryForObject(
                "select count(1) from m_savings_account sa join m_client c on c.id = sa.client_id join m_office o on o.id = c.office_id "
                        + "where sa.id = ? and o.hierarchy like ?",
                Integer.class, savingsId, hierarchy);
        if (count == null || count == 0) {
            reject("passbook.office.forbidden", "The savings account is outside the current office hierarchy.");
        }
    }

    private SavingsPassbookEvent existingEvent(final SavingsPassbookEventType type, final String key) {
        return this.eventRepository.findByEventTypeEnumAndIdempotencyKey(type.getValue(), key).orElse(null);
    }

    private static String requiredKey(final JsonCommand command) {
        final String key = StringUtils.trimToNull(command.stringValueOfParameterNamed("idempotencyKey"));
        if (key == null) {
            reject("passbook.idempotency.required", "An idempotency key is required.");
        }
        return key;
    }

    private static String requiredNumber(final JsonCommand command) {
        final String number = StringUtils.trimToEmpty(command.stringValueOfParameterNamed("passbookNumber"));
        if (!NUMBER.matcher(number).matches()) {
            reject("passbook.number.invalid", "The passbook number must be three digits, including leading zeros.");
        }
        return number;
    }

    private static void requireReason(final JsonCommand command) {
        if (StringUtils.isBlank(command.stringValueOfParameterNamed("reason"))) {
            reject("passbook.reason.required", "A reason is required.");
        }
    }

    private static int requiredPositive(final JsonCommand command, final String name) {
        final Integer value = command.integerValueOfParameterNamed(name);
        if (value == null || value < 1) {
            reject("passbook.page.invalid", "Page must be 1 or greater.");
        }
        return value;
    }

    private static int requiredLine(final JsonCommand command, final String name) {
        final Integer value = command.integerValueOfParameterNamed(name);
        if (value == null || value < 1 || value > Candidate15PassbookLayout.LINES_PER_PAGE) {
            reject("passbook.line.invalid", "The booklet line must be from 1 to 20.");
        }
        return value;
    }

    private static List<Long> transactionIds(final JsonCommand command) {
        final JsonArray array = command.arrayOfParameterNamed("transactionIds");
        if (array == null || array.isEmpty()) {
            reject("passbook.print.ids.required", "The confirmed transaction ids are required.");
        }
        final List<Long> ids = new ArrayList<>();
        for (final JsonElement element : array) {
            ids.add(element.getAsLong());
        }
        return ids;
    }

    private static SavingsPassbookStatus statusNamed(final String name) {
        if (StringUtils.isBlank(name)) {
            reject("passbook.status.required", "A status is required.");
        }
        try {
            return SavingsPassbookStatus.valueOf(name.trim().toUpperCase());
        } catch (final IllegalArgumentException ex) {
            reject("passbook.status.invalid", "Unknown passbook status " + name);
            return null;
        }
    }

    private static void reject(final String code, final String message) {
        throw new GeneralPlatformDomainRuleException("error.msg.savings." + code, message);
    }
}
