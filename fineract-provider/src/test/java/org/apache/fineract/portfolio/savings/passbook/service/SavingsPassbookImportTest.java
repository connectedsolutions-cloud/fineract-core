package org.apache.fineract.portfolio.savings.passbook.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.portfolio.accountdetails.domain.AccountType;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransactionRepository;
import org.apache.fineract.portfolio.savings.domain.SavingsProduct;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbook;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookEvent;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookEventRepository;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookLineRepository;
import org.apache.fineract.portfolio.savings.passbook.domain.SavingsPassbookRepository;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class SavingsPassbookImportTest {

    private final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    private final SavingsAccountRepository accounts = mock(SavingsAccountRepository.class);
    private final SavingsAccountTransactionRepository transactions = mock(SavingsAccountTransactionRepository.class);
    private final SavingsPassbookRepository books = mock(SavingsPassbookRepository.class);
    private final SavingsPassbookEventRepository events = mock(SavingsPassbookEventRepository.class);
    private final SavingsPassbookLineRepository lines = mock(SavingsPassbookLineRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JsonCommand command = mock(JsonCommand.class);
    private final SavingsPassbookWritePlatformService service = new SavingsPassbookWritePlatformService(context, accounts, transactions,
            books, events, lines, jdbc);

    @BeforeEach
    void setup() {
        final AppUser user = mock(AppUser.class);
        final Office office = mock(Office.class);
        when(context.authenticatedUser()).thenReturn(user);
        when(user.getOffice()).thenReturn(office);
        when(user.getId()).thenReturn(1L);
        when(office.getId()).thenReturn(1L);
        when(office.getHierarchy()).thenReturn(".1.");
        when(jdbc.queryForObject(anyString(), eq(Integer.class), anyLong(), anyString())).thenReturn(1);
        when(command.getSavingsId()).thenReturn(12L);
        when(command.stringValueOfParameterNamed("idempotencyKey")).thenReturn("import:one");
        when(command.stringValueOfParameterNamed("sourceExternalId")).thenReturn("AHO_LIBRETA|001|002|0000000001");
        when(command.stringValueOfParameterNamed("passbookNumber")).thenReturn("002");
        when(command.jsonElement("sourceTypeRaw")).thenReturn(new JsonPrimitive("T"));
        when(command.bigDecimalValueOfParameterNamed("sourcePrintLine")).thenReturn(new BigDecimal("29"));
        when(command.localDateValueOfParameterNamed("assignedDate")).thenReturn(LocalDate.of(2023, 3, 14));
        when(books.findBySourceExternalId(anyString())).thenReturn(Optional.empty());
        when(books.findByPassbookNumber(anyString())).thenReturn(Optional.empty());
        when(books.findBySavingsAccountIdAndStatusEnum(anyLong(), any())).thenReturn(Optional.empty());
        when(events.findByEventTypeEnumAndIdempotencyKey(any(), anyString())).thenReturn(Optional.empty());
        when(books.saveAndFlush(any())).thenAnswer(invocation -> {
            final SavingsPassbook book = invocation.getArgument(0);
            book.setId(91L);
            return book;
        });
        final SavingsAccount account = mock(SavingsAccount.class);
        final SavingsProduct product = mock(SavingsProduct.class);
        when(accounts.findById(12L)).thenReturn(Optional.of(account));
        when(account.getId()).thenReturn(12L);
        when(account.getClient()).thenReturn(mock(Client.class));
        when(account.getAccountType()).thenReturn(AccountType.INDIVIDUAL);
        when(account.getDepositType()).thenReturn(100);
        when(account.isActive()).thenReturn(true);
        when(account.savingsProduct()).thenReturn(product);
        when(product.isPassbookEnabled()).thenReturn(true);
        when(product.getNumberingCode()).thenReturn("4V1");
    }

    @Test
    void importsNullStatusAndRawLineWithoutCreatingNativeCursorOrFinancialState() {
        service.importPassbook(command);
        final ArgumentCaptor<SavingsPassbook> book = ArgumentCaptor.forClass(SavingsPassbook.class);
        verify(books).saveAndFlush(book.capture());
        assertEquals("002", book.getValue().getPassbookNumber());
        assertEquals(0, book.getValue().getStatusEnum());
        assertNull(book.getValue().getSourceStatusRaw());
        assertEquals(new BigDecimal("29"), book.getValue().getSourcePrintLine());
        assertNull(book.getValue().getNextLineInPage());
        assertNull(book.getValue().getNextPageNumber());
        assertNull(book.getValue().getLayoutProfileVersion());
        assertNull(book.getValue().getActiveSavingsAccountId());
        final ArgumentCaptor<SavingsPassbookEvent> event = ArgumentCaptor.forClass(SavingsPassbookEvent.class);
        verify(events).saveAndFlush(event.capture());
        assertEquals(1, event.getValue().getEventTypeEnum());
        assertEquals(0, event.getValue().getNewStatusEnum());
        verifyNoInteractions(transactions, lines);
    }

    @Test
    void preservesBlankSourceStatusSeparatelyFromNullAndLeavesNullCloseId() {
        when(command.jsonElement("sourceStatusRaw")).thenReturn(new JsonPrimitive(""));
        service.importPassbook(command);
        final ArgumentCaptor<SavingsPassbook> book = ArgumentCaptor.forClass(SavingsPassbook.class);
        verify(books).saveAndFlush(book.capture());
        assertEquals("", book.getValue().getSourceStatusRaw());
        assertNull(book.getValue().getSourceDailyCloseId());
        assertEquals(0, book.getValue().getStatusEnum());
    }

    @Test
    void importsExplicitActiveStatus() {
        when(command.jsonElement("sourceStatusRaw")).thenReturn(new JsonPrimitive("1"));
        service.importPassbook(command);
        final ArgumentCaptor<SavingsPassbook> book = ArgumentCaptor.forClass(SavingsPassbook.class);
        verify(books).saveAndFlush(book.capture());
        assertEquals(100, book.getValue().getStatusEnum());
        assertEquals(12L, book.getValue().getActiveSavingsAccountId());
    }

    @Test
    void importsExplicitInactiveWithoutInventingClosureChronology() {
        when(command.jsonElement("sourceStatusRaw")).thenReturn(new JsonPrimitive("0"));
        service.importPassbook(command);
        final ArgumentCaptor<SavingsPassbook> book = ArgumentCaptor.forClass(SavingsPassbook.class);
        verify(books).saveAndFlush(book.capture());
        assertEquals(200, book.getValue().getStatusEnum());
        assertNull(book.getValue().getActiveSavingsAccountId());
        assertNull(book.getValue().getClosedOnDate());
    }

    @Test
    void newlyCreatedVistaProductGetsTheBootstrapPassbookConfiguration() {
        final SavingsProduct product = mock(SavingsProduct.class, CALLS_REAL_METHODS);
        product.setNumberingCode("4V1");
        assertEquals(true, product.isPassbookEnabled());
        assertEquals("candidate15", product.getPassbookLayoutProfileKey());
        product.setNumberingCode("4P1");
        assertEquals(false, product.isPassbookEnabled());
        assertNull(product.getPassbookLayoutProfileKey());
    }

    @Test
    void rejectsUnknownSourceFlagsAndInvalidIdentityBeforeWrites() {
        when(command.jsonElement("sourceStatusRaw")).thenReturn(new JsonPrimitive("Y"));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.importPassbook(command));
        verify(books, never()).saveAndFlush(any());
        verifyNoInteractions(transactions, lines);
    }

    @Test
    void recoveryPreservesNativeTerminalStatusAndCursor() {
        final SavingsPassbook book = new SavingsPassbook();
        book.setId(91L);
        book.setSavingsAccountId(12L);
        book.setPassbookNumber("002");
        book.setAssignedDate(LocalDate.of(2023, 3, 14));
        book.setSourceTypeRaw("T");
        book.setSourcePrintLine(new BigDecimal("29"));
        book.setStatusEnum(400);
        book.setNextPageNumber(2);
        book.setNextLineInPage(4);
        when(books.findBySourceExternalId(anyString())).thenReturn(Optional.of(book));
        service.importPassbook(command);
        assertEquals(400, book.getStatusEnum());
        assertEquals(4, book.getNextLineInPage());
        verify(books, never()).saveAndFlush(any());
        verifyNoInteractions(transactions, lines, accounts);
        when(command.stringValueOfParameterNamed("passbookNumber")).thenReturn("003");
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.importPassbook(command));
    }
}
