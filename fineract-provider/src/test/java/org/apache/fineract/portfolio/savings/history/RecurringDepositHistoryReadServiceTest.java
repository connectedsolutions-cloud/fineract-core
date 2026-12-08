package org.apache.fineract.portfolio.savings.history;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.datascope.DataScopeClause;
import org.apache.fineract.infrastructure.security.datascope.DataScopeService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.data.CurrencyData;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.data.RecurringDepositAccountData;
import org.apache.fineract.portfolio.savings.exception.DepositAccountNotFoundException;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Event;
import org.apache.fineract.portfolio.savings.service.DepositAccountReadPlatformService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class RecurringDepositHistoryReadServiceTest {

    private final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    private final DepositAccountReadPlatformService accounts = mock(DepositAccountReadPlatformService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AppUser user = mock(AppUser.class);
    private final DataScopeService dataScope = mock(DataScopeService.class);
    private final RecurringDepositHistoryReadService service = new RecurringDepositHistoryReadService(context, accounts, dataScope, jdbc);

    @BeforeEach
    void setup() {
        when(context.authenticatedUser()).thenReturn(user);
        when(dataScope.forSavings("sa", "c")).thenReturn(DataScopeClause.NONE);
        RecurringDepositAccountData account = mock(RecurringDepositAccountData.class);
        CurrencyData currency = mock(CurrencyData.class);
        when(account.getId()).thenReturn(7L);
        when(account.getClientId()).thenReturn(3L);
        when(account.getCurrency()).thenReturn(currency);
        when(currency.getCode()).thenReturn("USD");
        when(accounts.retrieveOne(DepositAccountType.RECURRING_DEPOSIT, 7L)).thenReturn(account);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(7L))).thenReturn(1);
    }

    /**
     * @businessCapability accounts.history role=verification
     */
    @Test
    void hidesOnlyRoutineAccrualsBeforeCountingAndPaginationWithoutLosingReversedOriginals() {
        when(jdbc.queryForList(contains("LEFT JOIN m_appuser u ON u.id=t.created_by"), eq(7L)))
                .thenReturn(List.of(transaction(1, 10, false, false), transaction(2, 1, false, false),
                        transaction(3, 10, true, false), transaction(4, 10, false, true)));
        var page = service.list(7L, false, "all", null, null, 0, 1);
        assertEquals(3, page.total());
        assertEquals("transaction:2", page.events().get(0).id());
        assertEquals("2.500000", page.events().get(0).amount());
        assertEquals(4, service.list(7L, true, "all", null, null, 0, 30).total());
        assertEquals("transaction:3", service.list(7L, false, "all", null, null, 1, 1).events().get(0).id());
    }

    @Test
    void allowsDirectAccrualSelectionWhileListDefaultsToHiddenAndDoesNotQueryRestrictedEvidence() {
        when(jdbc.queryForList(contains("LEFT JOIN m_appuser u ON u.id=t.created_by"), eq(7L)))
                .thenReturn(List.of(transaction(1, 10, false, false)));
        var detail = service.detail(7L, "transaction:1");
        assertTrue(detail.event().routineAccrual());
        assertTrue(detail.sources().stream().anyMatch(s -> s.name().equals("journals") && s.status().equals("restricted")));
        verify(jdbc, never()).queryForList(contains("acc_gl_journal_entry"), any(Object[].class));
        verify(jdbc, never()).queryForList(contains("m_treasury_movement"), any(Object[].class));
        verify(jdbc, never()).queryForList(contains("m_savings_cashier_movement"), any(Object[].class));
    }

    @Test
    void authorizesAccountScopeBeforeAnyEvidenceQuery() {
        when(accounts.retrieveOne(DepositAccountType.RECURRING_DEPOSIT, 7L)).thenThrow(new DepositAccountNotFoundException(DepositAccountType.RECURRING_DEPOSIT, 7L));
        assertThrows(DepositAccountNotFoundException.class, () -> service.detail(7L, "transaction:1"));
        verify(jdbc, never()).queryForList(anyString(), any(Object[].class));
        verify(user).validateHasReadPermission("RECURRINGDEPOSITACCOUNT");
    }

    @Test
    void rejectsGroupGsimAndNonRecurringDepositAccountsBeforeLoadingHistory() {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(7L))).thenReturn(0);
        assertThrows(DepositAccountNotFoundException.class, () -> service.list(7L, false, "all", null, null, 0, 30));
        verify(jdbc, never()).queryForList(anyString(), any(Object[].class));
    }

    @Test
    void rejectsInvalidDatesAndBoundsAndDoesNotAcceptForeignEventIds() {
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.list(7L, false, "all", "bad", null, 0, 30));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.list(7L, false, "all", "2026-12-07", "2026-12-01", 0, 30));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.list(7L, false, "all", null, null, -1, 30));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.list(7L, false, "all", null, null, 0, 101));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.detail(7L, "transaction:999"));
    }

    @Test
    void filtersCombinedSourcesWithInclusiveDatesAndStableSameDayOrder() {
        Event lifecycle = event("lifecycle:approved", "lifecycle", "2026-12-06");
        Event passbook = event("renewal:2", "renewal", "2026-12-07");
        Event transaction = event("transaction:1", "transaction", "2026-12-07");
        var all = RecurringDepositHistoryReadService.filter(List.of(transaction, lifecycle, passbook), false, "all",
                LocalDate.of(2026, 12, 6), LocalDate.of(2026, 12, 7));
        assertEquals(List.of(passbook, transaction, lifecycle), all);
        assertEquals(List.of(passbook), RecurringDepositHistoryReadService.filter(all, false, "renewal", null, null));
    }

    @Test
    void readsPersistedJournalGroupsWithoutGuessingPrefixesAndSeparatesAbsentEvidence() {
        when(user.hasAnyPermission(anyString(), eq("ALL_FUNCTIONS_READ"))).thenReturn(true);
        when(jdbc.queryForList(contains("LEFT JOIN m_appuser u ON u.id=t.created_by"), eq(7L)))
                .thenReturn(List.of(transaction(1, 1, false, false)));
        when(jdbc.queryForList(contains("SELECT DISTINCT j.transaction_id"), eq(1L), eq(1L)))
                .thenReturn(List.of(Map.of("transaction_id", "actual-original-group", "ref_num", "202612-000123"),
                        Map.of("transaction_id", "actual-counter-group", "ref_num", "202612-000124")));
        var detail = service.detail(7L, "transaction:1");
        assertEquals(List.of("actual-original-group", "actual-counter-group"), detail.evidence().stream()
                .filter(e -> e.kind().equals("journal")).map(SavingsHistoryData.Evidence::id).toList());
        assertTrue(detail.sources().stream().anyMatch(source -> source.name().equals("treasury") && source.status().equals("not_recorded")));
    }

    @Test
    void reportsOptionalSourceFailureRatherThanClaimingAnEmptyHistory() {
        when(user.hasAnyPermission(anyString(), eq("ALL_FUNCTIONS_READ"))).thenReturn(true);
        when(jdbc.queryForList(contains("WHERE sa.reinvestment_source_account_id=?"), eq(7L), eq(3L)))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("private server message"));
        var page = service.list(7L, false, "all", null, null, 0, 30);
        assertTrue(page.sources().stream().anyMatch(source -> source.name().equals("renewals") && source.status().equals("unavailable")));
    }

    @Test
    void deniesOutOfScopeOrExcludedAccountsBeforeReadingAnyAccountDetails() {
        when(dataScope.forSavings("sa", "c")).thenReturn(new DataScopeClause(" AND 1=0", List.of()));
        when(jdbc.queryForObject(contains("AND 1=0"), eq(Integer.class), eq(7L))).thenReturn(0);
        assertThrows(DepositAccountNotFoundException.class, () -> service.list(7L, false, "all", null, null, 0, 30));
        verify(accounts, never()).retrieveOne(any(), anyLong());
        verify(jdbc, never()).queryForList(anyString(), anyLong());
    }

    @Test
    void hiddenAccrualIsDirectlyReadableButForeignOrMalformedEventsAreRejected() {
        when(jdbc.queryForList(contains("LEFT JOIN m_appuser u ON u.id=t.created_by"), eq(7L)))
                .thenReturn(List.of(transaction(10, 10, false, false)));
        assertEquals("transaction:10", service.detail(7L, "transaction:10").event().id());
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.detail(7L, "transaction:999"));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.detail(7L, "passbook:8"));
    }

    @Test
    void renewalNeedsRecordedSuccessorActivationAndKeepsExactAccountIdentity() {
        when(user.hasAnyPermission(anyString(), eq("ALL_FUNCTIONS_READ"))).thenReturn(true);
        when(jdbc.queryForList(contains("WHERE sa.reinvestment_source_account_id=?"), eq(7L), eq(3L)))
                .thenReturn(List.of(Map.of("id", 8L, "client_id", 3L, "activatedon_date", Date.valueOf("2026-12-08")),
                        Map.of("id", 9L, "client_id", 3L)));
        var page = service.list(7L, false, "renewal", null, null, 0, 30);
        assertEquals(1, page.total());
        assertEquals("renewal:8", page.events().get(0).id());
        assertTrue(service.detail(7L, "renewal:8").evidence().stream()
                .anyMatch(e -> e.kind().equals("recurring_deposit_account") && e.accountId().equals(8L)));
    }

    @Test
    void rejectsPermissionBeforeDataScopeAccountOrEvidenceReads() {
        SecurityException denied = new SecurityException("fixture denial");
        doThrow(denied).when(user).validateHasReadPermission("RECURRINGDEPOSITACCOUNT");
        assertSame(denied, assertThrows(SecurityException.class, () -> service.list(7L, false, "all", null, null, 0, 30)));
        verifyNoInteractions(dataScope, accounts, jdbc);
    }

    @Test
    void keepsNegativeAccrualAdjustmentsVisibleWithoutEnablingRoutineAccruals() {
        Map<String, Object> adjustment = transaction(6, 10, false, false);
        adjustment.put("amount", new BigDecimal("-0.250000"));
        when(jdbc.queryForList(contains("LEFT JOIN m_appuser u ON u.id=t.created_by"), eq(7L)))
                .thenReturn(List.of(transaction(1, 10, false, false), adjustment));
        var page = service.list(7L, false, "all", null, null, 0, 30);
        assertEquals(1, page.total());
        assertEquals("transaction:6", page.events().get(0).id());
        assertFalse(page.events().get(0).routineAccrual());
    }

    @Test
    void exposesCurrentScheduleAsNonFinancialEvidenceAndScopesExactInstructionAttempts() {
        when(user.hasAnyPermission(anyString(), eq("ALL_FUNCTIONS_READ"))).thenReturn(true);
        when(jdbc.queryForList(contains("FROM m_mandatory_savings_schedule"), eq(7L)))
            .thenReturn(List.of(Map.of("id", 70L, "duedate", Date.valueOf("2026-12-15"), "installment", 1,
                "deposit_amount", new BigDecimal("25.000000"), "completed_derived", false)));
        when(jdbc.queryForList(contains("FROM m_account_transfer_standing_instructions_history"), eq(7L), eq(7L)))
            .thenReturn(List.of(Map.of("id", 80L, "standing_instruction_id", 6L, "status", "failed",
                "execution_time", java.sql.Timestamp.valueOf("2026-12-07 10:30:00"), "amount", new BigDecimal("25.000000"))));
        var page = service.list(7L, false, "all", null, null, 0, 30);
        assertEquals(2, page.total());
        var schedule = service.detail(7L, "schedule:70");
        assertNull(schedule.event().amount());
        assertEquals("current_schedule", schedule.event().details().get("date_basis"));
        assertTrue(schedule.evidence().stream().anyMatch(e -> e.kind().equals("schedule") && e.id().equals("70")));
        var attempt = service.detail(7L, "instruction:80");
        assertNull(attempt.event().amount());
        assertEquals("25.000000", attempt.event().details().get("attempted_amount"));
        assertTrue(attempt.evidence().stream().anyMatch(e -> e.kind().equals("standing_instruction") && e.id().equals("6")));
        assertFalse(attempt.evidence().stream().anyMatch(e -> e.kind().equals("transfer")));
        assertEquals(1, service.list(7L, false, "schedule", null, null, 0, 30).total());
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.detail(7L, "instruction:999"));
    }

    @Test
    void instructionHistoryIsNotQueriedWithoutItsIndependentReadPermission() {
        var page = service.list(7L, false, "all", null, null, 0, 30);
        assertTrue(page.sources().stream().anyMatch(s -> s.name().equals("instructions") && s.status().equals("restricted")));
        verify(jdbc, never()).queryForList(contains("m_account_transfer_standing_instructions_history"), any(Object[].class));
    }

    private static Event event(String id, String category, String date) {
        return new Event(id, category, category, date, null, null, null, null, "none", false, false, false, null, null, Map.of());
    }

    private static Map<String, Object> transaction(long id, int type, boolean reversed, boolean reversal) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("transaction_type_enum", type);
        row.put("transaction_date", Date.valueOf("2026-12-07"));
        row.put("amount", new BigDecimal("2.500000"));
        row.put("is_reversed", reversed);
        row.put("is_reversal", reversal);
        return row;
    }
}
