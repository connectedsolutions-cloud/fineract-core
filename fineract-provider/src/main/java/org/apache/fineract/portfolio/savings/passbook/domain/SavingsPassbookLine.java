package org.apache.fineract.portfolio.savings.passbook.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.apache.fineract.infrastructure.core.domain.AbstractPersistableCustom;

@Entity
@Table(name = "credesal_savings_passbook_line")
@Getter
@Setter
@NoArgsConstructor
public class SavingsPassbookLine extends AbstractPersistableCustom<Long> {

    public static final int TRANSACTION = 1;

    @Column(name = "passbook_id", nullable = false)
    private Long passbookId;

    @Column(name = "event_id", nullable = false)
    private Long eventId;

    @Column(name = "entry_type_enum", nullable = false)
    private Integer entryTypeEnum = TRANSACTION;

    @Column(name = "savings_transaction_id")
    private Long savingsTransactionId;

    @Column(name = "page_number", nullable = false)
    private Integer pageNumber;

    @Column(name = "line_in_page", nullable = false)
    private Integer lineInPage;

    @Column(name = "layout_profile_version", nullable = false, length = 64)
    private String layoutProfileVersion;

    @Column(name = "rendered_text_snapshot", nullable = false)
    private String renderedTextSnapshot;

    @Column(name = "transaction_date_snapshot")
    private LocalDate transactionDateSnapshot;

    @Column(name = "description_snapshot", length = 120)
    private String descriptionSnapshot;

    @Column(name = "debit_snapshot", precision = 19, scale = 6)
    private BigDecimal debitSnapshot;

    @Column(name = "credit_snapshot", precision = 19, scale = 6)
    private BigDecimal creditSnapshot;

    @Column(name = "balance_snapshot", precision = 19, scale = 6)
    private BigDecimal balanceSnapshot;

    @Column(name = "printed_at", nullable = false)
    private LocalDateTime printedAt;

    @Column(name = "printed_by_id")
    private Long printedById;
}
