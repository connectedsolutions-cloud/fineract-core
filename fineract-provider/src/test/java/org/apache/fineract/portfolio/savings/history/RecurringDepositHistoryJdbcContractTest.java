package org.apache.fineract.portfolio.savings.history;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import org.apache.fineract.infrastructure.security.datascope.DataScopeClause;
import org.apache.fineract.infrastructure.security.datascope.DataScopeService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.data.CurrencyData;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.data.RecurringDepositAccountData;
import org.apache.fineract.portfolio.savings.service.DepositAccountReadPlatformService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Executes the projections against a disposable database using the actual owning table/column names. */
class RecurringDepositHistoryJdbcContractTest {

    /**
     * @businessCapability accounts.history role=verification
     */
    @Test
    void executesRecordedTransactionsAndAllEvidenceQueriesWithUtcAuditColumns() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        try (Connection connection = DriverManager.getConnection(url)) {
            JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url));
            // Columns below follow native entities/migrations; deliberately no legacy createdby_id column.
            for (String ddl : new String[] {
                    "CREATE TABLE m_savings_account(id BIGINT,deposit_type_enum INT,client_id BIGINT,group_id BIGINT,gsim_id BIGINT,account_type_enum INT,reinvestment_source_account_id BIGINT,activatedon_date DATE,submittedon_date DATE)",
                    "CREATE TABLE m_mandatory_savings_schedule(id BIGINT,savings_account_id BIGINT,duedate DATE,installment INT,deposit_amount DECIMAL(19,6),deposit_amount_completed_derived DECIMAL(19,6),completed_derived BOOLEAN,obligations_met_on_date DATE)",
                    "CREATE TABLE m_account_transfer_standing_instructions_history(id BIGINT,standing_instruction_id BIGINT,status VARCHAR(20),execution_time TIMESTAMP,amount DECIMAL(19,6))",
                    "CREATE TABLE m_account_transfer_standing_instructions(id BIGINT,account_transfer_details_id BIGINT)",
                    "CREATE TABLE m_account_transfer_details(id BIGINT,from_savings_account_id BIGINT,to_savings_account_id BIGINT)",
                    "CREATE TABLE m_client(id BIGINT)", "CREATE TABLE m_appuser(id BIGINT,username VARCHAR(100))",
                    "CREATE TABLE m_savings_account_transaction(id BIGINT,savings_account_id BIGINT,transaction_type_enum INT,transaction_date DATE,created_on_utc TIMESTAMP WITH TIME ZONE,created_by BIGINT,submitted_on_date DATE,amount DECIMAL(19,6),running_balance_derived DECIMAL(19,6),is_reversed BOOLEAN,is_reversal BOOLEAN,original_transaction_id BIGINT,release_id_of_hold_amount BIGINT,reason_for_block VARCHAR(100))",
                    "CREATE TABLE credesal_savings_passbook(id BIGINT,savings_account_id BIGINT,passbook_number VARCHAR(20))",
                    "CREATE TABLE credesal_savings_passbook_event(id BIGINT,passbook_id BIGINT,event_type_enum INT,effective_date DATE,created_at TIMESTAMP,reason_text VARCHAR(100),prior_status_enum INT,new_status_enum INT,prior_page_number INT,new_page_number INT,prior_line_in_page INT,new_line_in_page INT,related_passbook_id BIGINT,performed_by_id BIGINT)",
                    "CREATE TABLE m_account_transfer_transaction(id BIGINT,from_savings_transaction_id BIGINT,to_savings_transaction_id BIGINT,from_loan_transaction_id BIGINT,to_loan_transaction_id BIGINT)",
                    "CREATE TABLE acc_gl_journal_entry(id BIGINT,transaction_id VARCHAR(50),ref_num VARCHAR(20),savings_transaction_id BIGINT,reversal_id BIGINT)",
                    "CREATE TABLE m_savings_cashier_movement(transaction_id BIGINT,cashier_id BIGINT,instrument VARCHAR(10),direction VARCHAR(3),amount DECIMAL(19,6),movement_date DATE,confirmed_at TIMESTAMP WITH TIME ZONE,confirmed_by_user_id BIGINT)",
                    "CREATE TABLE m_cashiers(id BIGINT,teller_id BIGINT)",
                    "CREATE TABLE m_treasury_movement(id BIGINT,business_date DATE,movement_type VARCHAR(40),status VARCHAR(20),bank_reference VARCHAR(100),journal_transaction_id VARCHAR(50),ref_num VARCHAR(20))",
                    "CREATE TABLE m_treasury_movement_line(movement_id BIGINT,bank_account_id BIGINT,direction VARCHAR(10),amount DECIMAL(19,6))",
                    "CREATE TABLE m_treasury_bank_account(id BIGINT,name VARCHAR(100))",
                    "CREATE TABLE m_treasury_movement_link(movement_id BIGINT,link_type VARCHAR(40),entity_id BIGINT)",
                    "CREATE TABLE m_savings_account_charge_paid_by(savings_account_transaction_id BIGINT,savings_account_charge_id BIGINT,amount DECIMAL(19,6))",
                    "CREATE TABLE m_savings_account_transaction_tax_details(savings_transaction_id BIGINT,tax_component_id BIGINT,amount DECIMAL(19,6))" }) {
                jdbc.execute(ddl);
            }
            jdbc.update("INSERT INTO m_client VALUES(3)");
            jdbc.update("INSERT INTO m_savings_account VALUES(7,300,3,NULL,NULL,1,NULL,DATE '2026-12-01',DATE '2026-12-01')");
            jdbc.update("INSERT INTO m_savings_account VALUES(8,300,3,NULL,NULL,1,7,DATE '2026-12-08',DATE '2026-12-08')");
            jdbc.update("INSERT INTO m_savings_account VALUES(9,100,3,NULL,NULL,1,NULL,DATE '2026-12-01',DATE '2026-12-01')");
            jdbc.update("INSERT INTO m_appuser VALUES(2,'fixture-operator')");
            jdbc.update(
                    "INSERT INTO m_savings_account_transaction VALUES(1,7,1,DATE '2026-12-07',TIMESTAMP WITH TIME ZONE '2026-12-07 14:00:00+00',2,DATE '2026-12-07',10.123456,10.123456,FALSE,FALSE,NULL,NULL,NULL)");
            jdbc.update(
                    "INSERT INTO m_savings_account_transaction VALUES(2,7,10,DATE '2026-12-07',TIMESTAMP WITH TIME ZONE '2026-12-07 14:00:00+00',2,DATE '2026-12-07',0.123456,10.123456,FALSE,FALSE,NULL,NULL,NULL)");
            jdbc.update("INSERT INTO credesal_savings_passbook VALUES(8,7,'002')");
            jdbc.update(
                    "INSERT INTO credesal_savings_passbook_event VALUES(9,8,3,DATE '2026-12-07',TIMESTAMP '2026-12-07 08:00:00','fixture',100,100,1,1,1,2,NULL,2)");
            jdbc.update(
                    "INSERT INTO m_savings_account_transaction VALUES(3,9,1,DATE '2026-12-07',TIMESTAMP WITH TIME ZONE '2026-12-07 14:00:00+00',2,DATE '2026-12-07',10.123456,10.123456,FALSE,FALSE,NULL,NULL,NULL)");
            jdbc.update("INSERT INTO m_account_transfer_transaction VALUES(11,1,3,NULL,NULL)");
            jdbc.update("INSERT INTO acc_gl_journal_entry VALUES(10,'actual-group','202612-000001',1,11)");
            jdbc.update("INSERT INTO acc_gl_journal_entry VALUES(11,'actual-counter','202612-000002',NULL,NULL)");
            jdbc.update("INSERT INTO m_cashiers VALUES(4,5)");
            jdbc.update(
                    "INSERT INTO m_savings_cashier_movement VALUES(1,4,'CASH','IN',10.123456,DATE '2026-12-07',TIMESTAMP WITH TIME ZONE '2026-12-07 14:00:00+00',2)");
            jdbc.update(
                    "INSERT INTO m_treasury_movement VALUES(20,DATE '2026-12-07','savings_bank_deposit','POSTED','fixture-bank-ref','actual-group','202612-000001')");
            jdbc.update("INSERT INTO m_treasury_movement_line VALUES(20,21,'DEBIT',10.123456)");
            jdbc.update("INSERT INTO m_treasury_bank_account VALUES(21,'Fixture bank')");
            jdbc.update("INSERT INTO m_treasury_movement_link VALUES(20,'savings_transaction',1)");
            jdbc.update("INSERT INTO m_savings_account_charge_paid_by VALUES(1,90,0.5)");
            jdbc.update("INSERT INTO m_savings_account_transaction_tax_details VALUES(1,91,0.1)");

            jdbc.update(
                    "INSERT INTO m_mandatory_savings_schedule VALUES(70,7,DATE '2026-12-15',1,25.000000,0,FALSE,NULL),(71,9,DATE '2026-12-15',1,99,0,FALSE,NULL)");
            jdbc.update("INSERT INTO m_account_transfer_details VALUES(100,9,7),(101,9,9)");
            jdbc.update("INSERT INTO m_account_transfer_standing_instructions VALUES(6,100),(7,101)");
            jdbc.update(
                    "INSERT INTO m_account_transfer_standing_instructions_history VALUES(80,6,'success',TIMESTAMP '2026-12-07 10:30:00',25.000000),(81,6,'failed',TIMESTAMP '2026-12-07 11:30:00',30.000000),(99,7,'success',TIMESTAMP '2026-12-07 11:30:00',99.000000)");

            PlatformSecurityContext context = mock(PlatformSecurityContext.class);
            AppUser user = mock(AppUser.class);
            when(context.authenticatedUser()).thenReturn(user);
            when(user.hasAnyPermission(anyString(), eq("ALL_FUNCTIONS_READ"))).thenReturn(true);
            DepositAccountReadPlatformService accounts = mock(DepositAccountReadPlatformService.class);
            RecurringDepositAccountData account = mock(RecurringDepositAccountData.class);
            CurrencyData currency = mock(CurrencyData.class);
            when(accounts.retrieveOne(DepositAccountType.RECURRING_DEPOSIT, 7L)).thenReturn(account);
            when(account.getId()).thenReturn(7L);
            when(account.getClientId()).thenReturn(3L);
            when(account.getCurrency()).thenReturn(currency);
            when(currency.getCode()).thenReturn("USD");
            DataScopeService scope = mock(DataScopeService.class);
            when(scope.forSavings("sa", "c")).thenReturn(DataScopeClause.NONE);
            RecurringDepositHistoryReadService service = new RecurringDepositHistoryReadService(context, accounts, scope, jdbc);
            var page = service.list(7L, false, "all", null, null, 0, 30);
            assertEquals(5, page.total()); // One transaction + one reinvestment + current schedule + two attempts;
                                           // routine accrual
                                           // excluded before count.
            assertEquals(6, service.list(7L, true, "all", null, null, 0, 30).total());
            assertEquals(1, service.list(7L, false, "schedule", null, null, 0, 30).total());
            assertEquals(2, service.list(7L, false, "instruction", null, null, 0, 30).total());
            assertEquals("30.000000", service.detail(7L, "instruction:81").event().details().get("attempted_amount"));
            assertNull(service.detail(7L, "instruction:81").event().amount());
            assertTrue(service.detail(7L, "schedule:70").evidence().stream().anyMatch(e -> e.kind().equals("schedule")));
            assertThrows(org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException.class,
                    () -> service.detail(7L, "schedule:71"));
            assertThrows(org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException.class,
                    () -> service.detail(7L, "instruction:99"));
            var detail = service.detail(7L, "transaction:1");
            assertEquals("10.123456", detail.event().amount());
            assertEquals("fixture-operator", detail.event().actor());
            assertTrue(detail.event().recordedAt().endsWith("Z"));
            assertTrue(detail.sources().stream().allMatch(source -> source.status().equals("available")
                    || source.status().equals("milestones_only") || source.status().equals("not_recorded")));
            assertTrue(detail.evidence().stream().anyMatch(e -> e.kind().equals("journal") && e.id().equals("actual-counter")));
            for (String kind : new String[] { "transaction", "transfer", "journal", "cashier", "treasury", "charge", "tax" }) {
                assertTrue(detail.evidence().stream().anyMatch(e -> e.kind().equals(kind)), kind);
            }
            assertTrue(detail.evidence().stream()
                    .anyMatch(e -> e.kind().equals("savings_transaction") && e.accountId().equals(9L) && e.id().equals("3")));
            assertTrue(service.detail(7L, "renewal:8").evidence().stream()
                    .anyMatch(e -> e.kind().equals("recurring_deposit_account") && e.id().equals("8")));
            when(user.hasAnyPermission("READ_SAVINGSACCOUNT", "ALL_FUNCTIONS_READ")).thenReturn(false);
            var restricted = service.detail(7L, "transaction:1");
            assertTrue(restricted.sources().stream()
                    .anyMatch(source -> source.name().equals("counterpart") && source.status().equals("restricted")));
            assertTrue(restricted.evidence().stream().noneMatch(e -> e.kind().equals("savings_transaction")));
            for (int type : new int[] { 100, 200, 400 }) {
                jdbc.update("UPDATE m_savings_account SET deposit_type_enum=? WHERE id=7", type);
                assertThrows(org.apache.fineract.portfolio.savings.exception.DepositAccountNotFoundException.class,
                        () -> service.list(7L, false, "all", null, null, 0, 30));
            }
            jdbc.update("UPDATE m_savings_account SET deposit_type_enum=300, group_id=50 WHERE id=7");
            assertThrows(org.apache.fineract.portfolio.savings.exception.DepositAccountNotFoundException.class,
                    () -> service.list(7L, false, "all", null, null, 0, 30));
            jdbc.update("UPDATE m_savings_account SET group_id=NULL, gsim_id=50 WHERE id=7");
            assertThrows(org.apache.fineract.portfolio.savings.exception.DepositAccountNotFoundException.class,
                    () -> service.list(7L, false, "all", null, null, 0, 30));
            jdbc.update("UPDATE m_savings_account SET gsim_id=NULL WHERE id=7");
            // Primary account 7 never includes another account's native transaction 3.
            assertThrows(org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException.class,
                    () -> service.detail(7L, "transaction:3"));
        }
    }
}
