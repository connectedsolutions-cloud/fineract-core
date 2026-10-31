package org.apache.fineract.portfolio.savings.passbook.domain;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SavingsPassbookLineRepository extends JpaRepository<SavingsPassbookLine, Long> {

    List<SavingsPassbookLine> findByPassbookIdOrderByPageNumberAscLineInPageAsc(Long passbookId);

    boolean existsByPassbookIdAndPageNumberAndLineInPage(Long passbookId, Integer pageNumber, Integer lineInPage);

    @Query("select l.savingsTransactionId from SavingsPassbookLine l where l.passbookId in "
            + "(select p.id from SavingsPassbook p where p.savingsAccountId = :accountId) and l.savingsTransactionId is not null")
    List<Long> findPrintedTransactionIds(@Param("accountId") Long accountId);

    @Query("select max(l.transactionDateSnapshot) from SavingsPassbookLine l where l.passbookId = :passbookId")
    java.time.LocalDate findLastPrintedDate(@Param("passbookId") Long passbookId);
}
