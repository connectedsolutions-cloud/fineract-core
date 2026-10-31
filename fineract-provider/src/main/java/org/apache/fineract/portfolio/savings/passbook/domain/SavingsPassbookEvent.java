package org.apache.fineract.portfolio.savings.passbook.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.apache.fineract.infrastructure.core.domain.AbstractPersistableCustom;
import org.apache.fineract.portfolio.savings.passbook.SavingsPassbookEventType;

@Entity
@Table(name = "credesal_savings_passbook_event")
@Getter
@Setter
@NoArgsConstructor
public class SavingsPassbookEvent extends AbstractPersistableCustom<Long> {

    @Column(name = "passbook_id", nullable = false)
    private Long passbookId;

    @Column(name = "event_type_enum", nullable = false)
    private Integer eventTypeEnum;

    @Column(name = "effective_date", nullable = false)
    private LocalDate effectiveDate;

    @Column(name = "prior_status_enum")
    private Integer priorStatusEnum;

    @Column(name = "new_status_enum")
    private Integer newStatusEnum;

    @Column(name = "prior_page_number")
    private Integer priorPageNumber;

    @Column(name = "new_page_number")
    private Integer newPageNumber;

    @Column(name = "prior_line_in_page")
    private Integer priorLineInPage;

    @Column(name = "new_line_in_page")
    private Integer newLineInPage;

    @Column(name = "layout_profile_version", length = 64)
    private String layoutProfileVersion;

    @Column(name = "related_passbook_id")
    private Long relatedPassbookId;

    @Column(name = "reason_code", length = 50)
    private String reasonCode;

    @Column(name = "reason_text", length = 500)
    private String reasonText;

    @Column(name = "office_id")
    private Long officeId;

    @Column(name = "performed_by_id")
    private Long performedById;

    @Column(name = "idempotency_key", nullable = false, length = 100)
    private String idempotencyKey;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public static SavingsPassbookEvent of(final SavingsPassbook book, final SavingsPassbookEventType type, final LocalDate effective,
            final Long userId, final Long officeId, final String idempotencyKey) {
        final SavingsPassbookEvent event = new SavingsPassbookEvent();
        event.passbookId = book.getId();
        event.eventTypeEnum = type.getValue();
        event.effectiveDate = effective;
        event.priorStatusEnum = book.getStatusEnum();
        event.priorPageNumber = book.getNextPageNumber();
        event.priorLineInPage = book.getNextLineInPage();
        event.layoutProfileVersion = book.getLayoutProfileVersion();
        event.officeId = officeId;
        event.performedById = userId;
        event.idempotencyKey = idempotencyKey;
        event.createdAt = LocalDateTime.now();
        return event;
    }
}
