package org.apache.fineract.portfolio.shareaccounts.history;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.UUID;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.data.CurrencyData;
import org.apache.fineract.portfolio.shareaccounts.data.ShareAccountData;
import org.apache.fineract.portfolio.shareaccounts.service.ShareAccountReadPlatformService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Synthetic isolated database; native table/column names are traced to entities/migrations, never an operational
 * tenant.
 */
class ShareHistoryJdbcContractTest {

    /**
     * @businessCapability accounts.history role=verification
     */
    @Test
    void executesAllProjectionsAndLinksExactOriginalCounterAndSettlementRecords() {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1";
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url));
        for (String ddl : new String[] {
                "CREATE TABLE m_share_account_transactions(id BIGINT,account_id BIGINT,transaction_date DATE,type_enum INT,status_enum INT,total_shares BIGINT,unit_price DECIMAL(19,6),amount DECIMAL(19,6),amount_paid DECIMAL(19,6),charge_amount DECIMAL(19,6),is_active BOOLEAN,payment_detail_id BIGINT,cashier_transaction_id BIGINT,redemption_savings_transaction_id BIGINT)",
                "CREATE TABLE m_share_account_yield_accrual(id BIGINT,share_account_id BIGINT,share_transaction_id BIGINT,accrual_date DATE,entry_type VARCHAR(20),base_amount DECIMAL(19,6),annual_rate DECIMAL(10,6),day_count_basis INT,accrued_amount DECIMAL(19,8),booked_amount DECIMAL(19,6),source_reference VARCHAR(100),imported BOOLEAN)",
                "CREATE TABLE m_share_account_yield_settlement(id BIGINT,share_account_id BIGINT,settlement_date DATE,amount DECIMAL(19,6),reference VARCHAR(100),savings_transaction_id BIGINT)",
                "CREATE TABLE credesal_share_certificate(id BIGINT,share_account_id BIGINT,certificate_date DATE,created_at TIMESTAMP,printed_at TIMESTAMP,certificate_number VARCHAR(50),provisional_number VARCHAR(50),native_status VARCHAR(25),source_system VARCHAR(32),represented_shares DECIMAL(18,2),share_serial_start BIGINT,share_serial_end BIGINT)",
                "CREATE TABLE m_share_account_dividend_details(id BIGINT,account_id BIGINT,amount DECIMAL(19,6),status INT,savings_transaction_id BIGINT,dividend_pay_out_id BIGINT)",
                "CREATE TABLE m_share_product_dividend_pay_out(id BIGINT,dividend_period_start_date DATE,dividend_period_end_date DATE,created_date TIMESTAMP WITH TIME ZONE)",
                "CREATE TABLE m_cashier_transactions(id BIGINT,txn_date DATE,txn_type INT,txn_amount DECIMAL(19,6),created_date TIMESTAMP,cashier_id BIGINT,entity_type VARCHAR(50),entity_id BIGINT)",
                "CREATE TABLE m_cashiers(id BIGINT,teller_id BIGINT)",
                "CREATE TABLE m_treasury_movement(id BIGINT,business_date DATE,created_on TIMESTAMP WITH TIME ZONE,amount DECIMAL(19,6),status VARCHAR(20),journal_transaction_id VARCHAR(50),ref_num VARCHAR(20),bank_reference VARCHAR(100),reverses_movement_id BIGINT,movement_type VARCHAR(40))",
                "CREATE TABLE m_treasury_movement_link(movement_id BIGINT,link_type VARCHAR(40),entity_id BIGINT)",
                "CREATE TABLE acc_gl_journal_entry(id BIGINT,transaction_id VARCHAR(50),transaction_date DATE,ref_num VARCHAR(20),share_transaction_id BIGINT,savings_transaction_id BIGINT,reversal_id BIGINT)",
                "CREATE TABLE m_payment_detail(id BIGINT,payment_type_id BIGINT,check_number VARCHAR(100),receipt_number VARCHAR(100),bank_number VARCHAR(100))",
                "CREATE TABLE m_payment_type(id BIGINT,value VARCHAR(100))",
                "CREATE TABLE m_share_account_charge_paid_by(share_transaction_id BIGINT,charge_transaction_id BIGINT,amount DECIMAL(19,6))",
                "CREATE TABLE m_share_account_charge(id BIGINT,is_active BOOLEAN)",
                "CREATE TABLE m_savings_account_transaction(id BIGINT,savings_account_id BIGINT,amount DECIMAL(19,6),transaction_date DATE,is_reversed BOOLEAN,original_transaction_id BIGINT)",
                "CREATE TABLE m_savings_account(id BIGINT,client_id BIGINT,group_id BIGINT,gsim_id BIGINT,deposit_type_enum INT)" })
            jdbc.execute(ddl);
        jdbc.update(
                "INSERT INTO m_share_account_transactions VALUES(1,7,DATE '2026-12-01',500,300,2,5,10.123456,10.123456,0,TRUE,40,30,NULL)");
        jdbc.update("INSERT INTO m_share_account_transactions VALUES(2,7,DATE '2026-12-07',800,300,0,0,0.123456,0,0,TRUE,NULL,NULL,NULL)");
        jdbc.update("INSERT INTO m_share_account_transactions VALUES(3,7,DATE '2026-12-03',500,300,1,5,5,0,0,FALSE,NULL,NULL,NULL)");
        jdbc.update("INSERT INTO m_share_account_transactions VALUES(99,8,DATE '2026-12-07',500,300,1,5,5,5,0,TRUE,NULL,NULL,NULL)");
        jdbc.update(
                "INSERT INTO m_share_account_yield_accrual VALUES(8,7,2,DATE '2026-12-07','ACCRUAL',10.123456,5,365,0.12345678,0.123456,'fixture',TRUE)");
        jdbc.update("INSERT INTO m_share_account_yield_settlement VALUES(9,7,DATE '2026-12-07',0.1,'fixture-settlement',50)");
        jdbc.update(
                "INSERT INTO credesal_share_certificate VALUES(10,7,DATE '2026-12-01',TIMESTAMP '2026-12-01 08:00:00',TIMESTAMP '2026-12-02 08:00:00','C001',NULL,'ISSUED','native',2,1,2)");
        jdbc.update(
                "INSERT INTO m_share_product_dividend_pay_out VALUES(11,DATE '2026-11-01',DATE '2026-11-30',TIMESTAMP WITH TIME ZONE '2026-12-01 14:00:00+00')");
        jdbc.update("INSERT INTO m_share_account_dividend_details VALUES(12,7,1,300,51,11)");
        jdbc.update("INSERT INTO m_share_account_dividend_details VALUES(13,7,1,100,NULL,11)");
        jdbc.update("INSERT INTO m_cashiers VALUES(20,21)");
        jdbc.update(
                "INSERT INTO m_cashier_transactions VALUES(30,DATE '2026-12-02',103,10.123456,TIMESTAMP '2026-12-02 08:00:00',20,'share account',7)");
        jdbc.update(
                "INSERT INTO m_cashier_transactions VALUES(31,DATE '2026-12-03',104,10.123456,TIMESTAMP '2026-12-03 08:00:00',20,'share account',7)");
        jdbc.update(
                "INSERT INTO m_treasury_movement VALUES(60,DATE '2026-12-02',TIMESTAMP WITH TIME ZONE '2026-12-02 14:00:00+00',10.123456,'REVERSED','actual-original','202612-000001','fixture-bank',NULL,'share_purchase_funding')");
        jdbc.update(
                "INSERT INTO m_treasury_movement VALUES(61,DATE '2026-12-03',TIMESTAMP WITH TIME ZONE '2026-12-03 14:00:00+00',10.123456,'POSTED','actual-counter','202612-000002','fixture-bank',60,'reversal')");
        jdbc.update("INSERT INTO m_treasury_movement_link VALUES(60,'share_payment',40)");
        jdbc.update("INSERT INTO acc_gl_journal_entry VALUES(70,'actual-original',DATE '2026-12-02','202612-000001',1,NULL,71)");
        jdbc.update("INSERT INTO acc_gl_journal_entry VALUES(71,'actual-counter',DATE '2026-12-03','202612-000002',NULL,NULL,NULL)");
        jdbc.update("INSERT INTO acc_gl_journal_entry VALUES(72,'actual-yield-payout',DATE '2026-12-07','202612-000003',NULL,50,NULL)");
        jdbc.update("INSERT INTO m_payment_type VALUES(41,'Bank transfer')");
        jdbc.update("INSERT INTO m_payment_detail VALUES(40,41,NULL,'fixture-receipt','fixture-bank')");
        jdbc.update("INSERT INTO m_share_account_charge VALUES(80,FALSE)");
        jdbc.update("INSERT INTO m_share_account_charge_paid_by VALUES(1,80,0.1)");
        jdbc.update("INSERT INTO m_savings_account VALUES(90,3,NULL,NULL,100)");
        jdbc.update("INSERT INTO m_savings_account_transaction VALUES(50,90,0.1,DATE '2026-12-07',FALSE,NULL)");
        jdbc.update("INSERT INTO m_savings_account_transaction VALUES(51,90,1,DATE '2026-12-06',FALSE,NULL)");

        PlatformSecurityContext context = mock(PlatformSecurityContext.class);
        AppUser user = mock(AppUser.class);
        when(context.authenticatedUser()).thenReturn(user);
        when(user.hasAnyPermission(anyString(), eq("ALL_FUNCTIONS_READ"))).thenReturn(true);
        ShareAccountReadPlatformService accounts = mock(ShareAccountReadPlatformService.class);
        ShareAccountData account = mock(ShareAccountData.class);
        CurrencyData currency = mock(CurrencyData.class);
        when(account.getClientId()).thenReturn(3L);
        when(account.getCurrency()).thenReturn(currency);
        when(currency.getCode()).thenReturn("USD");
        when(accounts.retrieveOne(7L, false)).thenReturn(account);
        ShareHistoryReadService history = new ShareHistoryReadService(context, accounts, jdbc);
        var page = history.list(7L, false, "all", null, null, 0, 100);
        assertTrue(page.sources().stream().noneMatch(s -> s.status().equals("unavailable")), () -> page.sources().toString());
        assertTrue(page.events().stream().noneMatch(e -> e.id().equals("transaction:2") || e.id().equals("transaction:99")));
        assertTrue(page.events().stream().anyMatch(e -> e.id().equals("transaction:3")));
        assertEquals(page.total() + 1, history.list(7L, true, "all", null, null, 0, 100).total());
        var purchase = history.detail(7L, "transaction:1");
        assertEquals("10.123456", purchase.event().amount());
        assertTrue(purchase.evidence().stream().anyMatch(e -> e.kind().equals("journal") && e.id().equals("actual-original")));
        assertTrue(purchase.evidence().stream().anyMatch(e -> e.kind().equals("journal") && e.id().equals("actual-counter")));
        assertTrue(purchase.evidence().stream().anyMatch(e -> e.kind().equals("cashier") && e.id().equals("30")));
        assertTrue(purchase.evidence().stream().anyMatch(e -> e.kind().equals("charge") && e.id().equals("80")));
        assertTrue(purchase.evidence().stream().anyMatch(e -> e.kind().equals("treasury") && e.id().equals("60")));
        var accrual = history.detail(7L, "transaction:2");
        assertEquals("0.123456", accrual.event().amount());
        assertEquals("0.12345678", accrual.event().details().get("accrued_amount"));
        var settlement = history.detail(7L, "settlement:9");
        assertEquals("yield.settlement", settlement.event().type());
        assertTrue(settlement.evidence().stream()
                .anyMatch(e -> e.kind().equals("savings_transaction") && e.id().equals("50") && e.accountId() == 90));
        assertTrue(settlement.evidence().stream().anyMatch(e -> e.kind().equals("journal") && e.id().equals("actual-yield-payout")));
        assertEquals("2026-12-06", history.detail(7L, "dividend:12").event().date());
        assertEquals("dividend_pool_recorded", history.detail(7L, "dividend:13").event().details().get("date_basis"));
        assertTrue(
                history.detail(7L, "printed:10").evidence().stream().anyMatch(e -> e.kind().equals("certificate") && e.id().equals("10")));
        assertTrue(history.detail(7L, "cashier:31").event().reversal());
        assertTrue(history.detail(7L, "treasury:61").event().reversal());
        // Pointer clearing must not hide retained account-owned custody/bank or native counterentries.
        jdbc.update("UPDATE m_share_account_transactions SET payment_detail_id=NULL,cashier_transaction_id=NULL WHERE id=1");
        var after = history.list(7L, false, "payment", null, null, 0, 100);
        assertEquals(4, after.total());
        var retained = history.detail(7L, "transaction:1");
        assertTrue(retained.evidence().stream().anyMatch(e -> e.kind().equals("treasury") && e.id().equals("60")));
        assertTrue(retained.evidence().stream().anyMatch(e -> e.kind().equals("treasury") && e.id().equals("61")));

        assertTrue(history.list(7L, false, "correction", null, null, 0, 100).events().stream()
                .anyMatch(e -> e.type().equals("correction.journal")));
        // Linked savings details remain independently restricted, even though the share event can be viewed.
        when(user.hasAnyPermission(eq("READ_SAVINGSACCOUNT"), eq("ALL_FUNCTIONS_READ"))).thenReturn(false);
        assertTrue(history.detail(7L, "settlement:9").evidence().stream().noneMatch(e -> e.kind().equals("savings_transaction")));
    }
}
