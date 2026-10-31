package org.apache.fineract.portfolio.savings.passbook.domain;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SavingsPassbookEventRepository extends JpaRepository<SavingsPassbookEvent, Long> {

    List<SavingsPassbookEvent> findByPassbookIdOrderByIdAsc(Long passbookId);

    Optional<SavingsPassbookEvent> findByEventTypeEnumAndIdempotencyKey(Integer eventTypeEnum, String idempotencyKey);
}
