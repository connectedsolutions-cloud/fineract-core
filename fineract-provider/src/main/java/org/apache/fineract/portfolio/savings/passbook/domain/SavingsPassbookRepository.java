package org.apache.fineract.portfolio.savings.passbook.domain;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SavingsPassbookRepository extends JpaRepository<SavingsPassbook, Long> {

    List<SavingsPassbook> findBySavingsAccountIdOrderByIdAsc(Long savingsAccountId);

    Optional<SavingsPassbook> findByPassbookNumber(String passbookNumber);

    Optional<SavingsPassbook> findBySourceExternalId(String sourceExternalId);

    Optional<SavingsPassbook> findBySavingsAccountIdAndStatusEnum(Long savingsAccountId, Integer statusEnum);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from SavingsPassbook p where p.id = :id")
    Optional<SavingsPassbook> findByIdForUpdate(@Param("id") Long id);
}
