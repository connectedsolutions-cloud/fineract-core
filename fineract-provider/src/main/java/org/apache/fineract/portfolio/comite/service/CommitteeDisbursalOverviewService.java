package org.apache.fineract.portfolio.comite.service;

import java.math.BigDecimal;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.portfolio.comite.domain.LoanCommitteeFundingRepository;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.service.LoanChargeService;
import org.springframework.stereotype.Service;

@Service
@org.springframework.transaction.annotation.Transactional(readOnly = true)
@RequiredArgsConstructor
public class CommitteeDisbursalOverviewService {

    private final LoanRepository loans;
    private final LoanCommitteeFundingRepository funding;
    private final LoanChargeService charges;

    public BigDecimal netAmount(Loan loan, Long sessionId) {
        var allocation = funding.findFirstByLoanIdOrderByIdDesc(loan.getId());
        if (allocation.isPresent() && Objects.equals(allocation.get().getSessionId(), sessionId)) {
            return allocation.get().getAmount(); // Original allocation remains stable after disbursal or return.
        }
        if (loan.isComitePreProcessed()) return null; // Historical ownership cannot be inferred.
        var date = DateUtils.getBusinessLocalDate();
        BigDecimal deductions = charges.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(loan, date);
        if (loan.getDisbursalMethodPaymentType() != null && Boolean.TRUE.equals(loan.getDisbursalMethodPaymentType().getIsCashPayment())) {
            for (var charge : loan.getActiveCharges()) {
                if (!loan.isProgressiveSchedule() && charge.getChargeTimeType().isAvailableAtCashier()) {
                    var tax = charges.chargeTaxCalculator(loan, charge, date);
                    deductions = deductions.add(tax.getChargeBaseAmount()).add(tax.getTaxAmount());
                }
            }
        }
        return loan.getPrincipal().getAmount().subtract(deductions).max(BigDecimal.ZERO);
    }

    public List<Map<String, Object>> summary(Long sessionId, Long officeId, Collection<Long> selectedIds) {
        Map<String, Map<String, Object>> groups = new TreeMap<>();
        for (Long id : new TreeSet<>(selectedIds)) {
            var found = loans.findById(id);
            if (found.isEmpty() || !Objects.equals(found.get().getOfficeId(), officeId)) continue;
            Loan loan = found.get();
            String currency = loan.getCurrencyCode();
            var row = groups.computeIfAbsent(currency, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("currencyCode", k);
                m.put("loanCount", 0);
                m.put("missingAmountCount", 0);
                m.put("unknownMethodCount", 0);
                for (String key : List.of("totalNetAmount", "cashAmount", "nonCashAmount", "unknownAmount"))
                    m.put(key, BigDecimal.ZERO);
                return m;
            });
            row.put("loanCount", (Integer) row.get("loanCount") + 1);
            var method = loan.getDisbursalMethodPaymentType();
            String bucket = method == null ? "unknownAmount"
                    : Boolean.TRUE.equals(method.getIsCashPayment()) ? "cashAmount" : "nonCashAmount";
            if (method == null) row.put("unknownMethodCount", (Integer) row.get("unknownMethodCount") + 1);
            BigDecimal net = netAmount(loan, sessionId);
            if (net == null) {
                row.put("missingAmountCount", (Integer) row.get("missingAmountCount") + 1);
                continue;
            }
            row.put("totalNetAmount", ((BigDecimal) row.get("totalNetAmount")).add(net));
            row.put(bucket, ((BigDecimal) row.get(bucket)).add(net));
        }
        return new ArrayList<>(groups.values());
    }
}
