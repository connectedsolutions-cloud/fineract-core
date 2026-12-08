package org.apache.fineract.portfolio.shareaccounts.history;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.Date;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.data.CurrencyData;
import org.apache.fineract.portfolio.shareaccounts.data.ShareAccountData;
import org.apache.fineract.portfolio.shareaccounts.service.ShareAccountReadPlatformService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

class ShareHistoryReadServiceTest {

    private final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    private final ShareAccountReadPlatformService accounts = mock(ShareAccountReadPlatformService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AppUser user = mock(AppUser.class);
    private final ShareHistoryReadService history = new ShareHistoryReadService(context, accounts, jdbc);

    @BeforeEach
    void setup() {
        when(context.authenticatedUser()).thenReturn(user);
        when(user.hasAnyPermission(eq("READ_SHAREACCOUNTPURCHASE"), eq("ALL_FUNCTIONS_READ"))).thenReturn(true);
        when(jdbc.queryForList(contains("FROM m_share_account_yield_accrual WHERE share_account_id=?"), eq(7L)))
                .thenReturn(List.of(accrual(1, "0.500000"), accrual(3, "0.100000"), accrual(4, "-0.100000")));

        ShareAccountData account = mock(ShareAccountData.class);
        CurrencyData currency = mock(CurrencyData.class);
        when(account.getClientId()).thenReturn(3L);
        when(account.getCurrency()).thenReturn(currency);
        when(currency.getCode()).thenReturn("USD");
        when(accounts.retrieveOne(7L, false)).thenReturn(account);
    }

    /**
     * @businessCapability accounts.history role=verification
     */
    @Test
    void includesInactiveRecordsAndFiltersOnlyRoutineAccrualsBeforePagination() {
        when(jdbc.queryForList(contains("FROM m_share_account_transactions WHERE account_id=?"), eq(7L)))
                .thenReturn(List.of(tx(1, 800, true, "0.500000"), tx(2, 500, true, "10.123456"),
                        tx(3, 800, false, "0.100000"), tx(4, 800, true, "-0.100000")));
        var page = history.list(7L, false, "all", null, null, 0, 1);
        assertEquals(3, page.total());
        assertEquals("transaction:2", page.events().getFirst().id());
        assertEquals("10.123456", page.events().getFirst().amount());
        assertEquals(4, history.list(7L, true, "all", null, null, 0, 30).total());
        assertEquals("transaction:3", history.list(7L, false, "all", null, null, 1, 1).events().getFirst().id());
        assertEquals("false", history.detail(7L, "transaction:3").event().details().get("is_active"));
    }

    @Test
    void opensHiddenAccrualDirectlyAndDoesNotQueryRestrictedSources() {
        when(jdbc.queryForList(contains("FROM m_share_account_transactions WHERE account_id=?"), eq(7L)))
                .thenReturn(List.of(tx(1, 800, true, "0.12")));
        var detail = history.detail(7L, "transaction:1");
        assertTrue(detail.event().routineAccrual());
        assertTrue(detail.sources().stream().anyMatch(s -> s.name().equals("journals") && s.status().equals("restricted")));
        verify(jdbc, never()).queryForList(contains("acc_gl_journal_entry"), any(Object[].class));
        verify(jdbc, never()).queryForList(contains("m_cashier_transactions"), any(Object[].class));
        verify(jdbc, never()).queryForList(contains("credesal_share_certificate"), any(Object[].class));
    }

    @Test
    void checksScopeBeforeAnyHistoryQuery() {
        when(accounts.retrieveOne(7L, false)).thenThrow(new GeneralPlatformDomainRuleException("test.scope", "Not visible"));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> history.detail(7L, "transaction:1"));
        verifyNoInteractions(jdbc);
        verify(user).validateHasReadPermission("SHAREACCOUNTPURCHASE");
    }

    @Test
    void reportsOptionalSourceFailureAndKeepsCoreHistory() {
        when(user.hasAnyPermission(eq("READ_SHAREACCOUNT"), eq("ALL_FUNCTIONS_READ"))).thenReturn(true);
        when(jdbc.queryForList(contains("credesal_share_certificate"), eq(7L)))
                .thenThrow(new DataAccessResourceFailureException("unavailable"));
        var page = history.list(7L, false, "all", null, null, 0, 30);
        assertTrue(page.sources().stream().anyMatch(s -> s.name().equals("certificates") && s.status().equals("unavailable")));
    }

    @Test
    void rejectsInvalidInputAndForeignEventIds() {
        assertThrows(GeneralPlatformDomainRuleException.class, () -> history.list(7L, false, "bad", null, null, 0, 30));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> history.list(7L, false, "all", "invalid", null, 0, 30));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> history.list(7L, false, "all", "2026-12-07", "2026-12-01", 0, 30));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> history.list(7L, false, "all", null, null, -1, 30));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> history.list(7L, false, "all", null, null, 0, 101));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> history.detail(7L, "transaction:999"));
        assertThrows(GeneralPlatformDomainRuleException.class, () -> history.detail(7L, "transaction:1 OR 1=1"));
    }

    @Test
    void retainsAnOpeningOrUnknownYieldEntryWhenSubledgerIsUnavailable() {
        when(jdbc.queryForList(contains("FROM m_share_account_transactions WHERE account_id=?"), eq(7L)))
                .thenReturn(List.of(tx(1, 800, true, "1.00")));
        when(jdbc.queryForList(contains("FROM m_share_account_yield_accrual WHERE share_account_id=?"), eq(7L)))
                .thenThrow(new DataAccessResourceFailureException("unavailable"));
        assertEquals(1, history.list(7L, false, "all", null, null, 0, 30).total());
    }

    private static Map<String, Object> accrual(long id, String booked) {
        return Map.of("id", 1000 + id, "share_transaction_id", id, "accrual_date", Date.valueOf("2026-12-07"), "entry_type", "ACCRUAL",
                "booked_amount", new java.math.BigDecimal(booked));
    }

    private static Map<String, Object> tx(long id, int type, boolean active, String amount) {
        return Map.of("id", id, "type_enum", type, "status_enum", 300, "transaction_date", Date.valueOf("2026-12-07"), "amount",
                new java.math.BigDecimal(amount), "is_active", active);
    }
}
