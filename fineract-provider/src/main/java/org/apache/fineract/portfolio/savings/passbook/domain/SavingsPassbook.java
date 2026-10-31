package org.apache.fineract.portfolio.savings.passbook.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.LocalDate;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.apache.fineract.infrastructure.core.domain.AbstractAuditableCustom;
import org.apache.fineract.portfolio.savings.passbook.Candidate15PassbookLayout;
import org.apache.fineract.portfolio.savings.passbook.SavingsPassbookStatus;

@Entity
@Table(name = "credesal_savings_passbook")
@Getter
@Setter
@NoArgsConstructor
public class SavingsPassbook extends AbstractAuditableCustom {

    @Column(name = "savings_account_id", nullable = false)
    private Long savingsAccountId;

    @Column(name = "passbook_number", nullable = false, length = 20)
    private String passbookNumber;

    @Column(name = "status_enum", nullable = false)
    private Integer statusEnum;

    @Column(name = "assigned_date")
    private LocalDate assignedDate;

    @Column(name = "issued_office_id")
    private Long issuedOfficeId;

    @Column(name = "issued_by_id")
    private Long issuedById;

    @Column(name = "next_page_number")
    private Integer nextPageNumber;

    @Column(name = "next_line_in_page")
    private Integer nextLineInPage;

    @Column(name = "layout_profile_version", length = 64)
    private String layoutProfileVersion;

    @Column(name = "replaces_passbook_id")
    private Long replacesPassbookId;

    @Column(name = "closed_on_date")
    private LocalDate closedOnDate;

    @Column(name = "closed_by_id")
    private Long closedById;

    @Column(name = "close_reason_enum")
    private Integer closeReasonEnum;

    @Column(name = "source_external_id", length = 100)
    private String sourceExternalId;

    @Column(name = "source_status_raw", length = 10)
    private String sourceStatusRaw;

    @Column(name = "source_type_raw", length = 10)
    private String sourceTypeRaw;

    @Column(name = "source_print_line", precision = 18, scale = 0)
    private BigDecimal sourcePrintLine;

    @Column(name = "source_daily_close_id", length = 12)
    private String sourceDailyCloseId;

    @Column(name = "active_savings_account_id")
    private Long activeSavingsAccountId;

    @Version
    @Column(name = "version", nullable = false)
    private Integer version;

    public SavingsPassbookStatus status() {
        return SavingsPassbookStatus.fromInt(this.statusEnum);
    }

    public boolean cursorInitialized() {
        return this.nextPageNumber != null && this.nextLineInPage != null;
    }

    public void activateFor(final Long accountId) {
        this.statusEnum = SavingsPassbookStatus.ACTIVE.getValue();
        this.activeSavingsAccountId = accountId;
    }

    public void closeAs(final SavingsPassbookStatus status, final LocalDate on, final Long userId) {
        this.statusEnum = status.getValue();
        this.closeReasonEnum = status.getValue();
        this.closedOnDate = on;
        this.closedById = userId;
        this.activeSavingsAccountId = null;
        this.nextPageNumber = null;
        this.nextLineInPage = null;
    }

    public void pinProfile() {
        if (this.layoutProfileVersion == null) {
            this.layoutProfileVersion = Candidate15PassbookLayout.PROFILE;
        }
    }
}
