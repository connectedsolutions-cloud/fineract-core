package org.apache.fineract.portfolio.savings.history;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.data.CurrencyData;
import org.apache.fineract.portfolio.savings.data.SavingsAccountData;
import org.apache.fineract.portfolio.savings.exception.SavingsAccountNotFoundException;
import org.apache.fineract.portfolio.savings.history.SavingsHistoryData.Event;
import org.apache.fineract.portfolio.savings.service.SavingsAccountReadPlatformService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class SavingsHistoryReadServiceTest {

    private final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    private final SavingsAccountReadPlatformService accounts = mock(SavingsAccountReadPlatformService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AppUser user = mock(AppUser.class);
    private final SavingsHistoryReadService service = new SavingsHistoryReadService(context, accounts, jdbc);

    @BeforeEach
    void setup() {
        when(context.authenticatedUser()).thenReturn(user);
        SavingsAccountData account = mock(SavingsAccountData.class);
        CurrencyData currency = mock(CurrencyData.class);
        when(account.getId()).thenReturn(7L);
        when(account.getClientId()).thenReturn(3L);
        when(account.getCurrency()).thenReturn(currency);
        when(currency.getCode()).thenReturn("USD");
        when(accounts.retrieveOne(7L)).thenReturn(account);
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
        when(accounts.retrieveOne(7L)).thenThrow(new SavingsAccountNotFoundException(7L));
        assertThrows(SavingsAccountNotFoundException.class, () -> service.detail(7L, "transaction:1"));
        verifyNoInteractions(jdbc);
        verify(user).validateHasReadPermission("SAVINGSACCOUNT");
    }

    @Test
    void rejectsGroupGsimAndNonSavingsAccountsBeforeLoadingHistory() {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(7L))).thenReturn(0);
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.list(7L, false, "all", null, null, 0, 30));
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
        Event passbook = event("passbook:2", "passbook", "2026-12-07");
        Event transaction = event("transaction:1", "transaction", "2026-12-07");
        var all = SavingsHistoryReadService.filter(List.of(transaction, lifecycle, passbook), false, "all",
                LocalDate.of(2026, 12, 6), LocalDate.of(2026, 12, 7));
        assertEquals(List.of(passbook, transaction, lifecycle), all);
        assertEquals(List.of(passbook), SavingsHistoryReadService.filter(all, false, "passbook", null, null));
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
        when(jdbc.queryForList(contains("FROM credesal_savings_passbook_event"), eq(7L)))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("private server message"));
        var page = service.list(7L, false, "all", null, null, 0, 30);
        assertTrue(page.sources().stream().anyMatch(source -> source.name().equals("passbooks") && source.status().equals("unavailable")));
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
