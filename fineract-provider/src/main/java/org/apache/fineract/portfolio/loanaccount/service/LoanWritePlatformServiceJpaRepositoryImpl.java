/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.portfolio.loanaccount.service;

import static org.apache.fineract.portfolio.loanaccount.domain.Loan.ACTUAL_DISBURSEMENT_DATE;
import static org.apache.fineract.portfolio.loanaccount.domain.Loan.CLOSED_ON_DATE;
import static org.apache.fineract.portfolio.loanaccount.domain.Loan.EXTERNAL_ID;
import static org.apache.fineract.portfolio.loanaccount.domain.Loan.PARAM_STATUS;
import static org.apache.fineract.portfolio.loanaccount.domain.Loan.TRANSACTION_DATE;
import static org.apache.fineract.portfolio.loanaccount.domain.Loan.WRITTEN_OFF_ON_DATE;

import com.google.common.collect.Lists;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.github.resilience4j.retry.annotation.Retry;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.fineract.accounting.cutoff.AccountingCutoffMigrationValidationService;
import org.apache.fineract.accounting.journalentry.service.LoanDisbursalReversalContext;
import org.apache.fineract.accounting.journalentry.service.RefinancingJournalContext;
import org.apache.fineract.cob.exceptions.AccountLockCannotBeOverruledException;
import org.apache.fineract.cob.service.LoanAccountLockService;
import org.apache.fineract.infrastructure.codes.domain.CodeValue;
import org.apache.fineract.infrastructure.codes.domain.CodeValueRepositoryWrapper;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.configuration.service.TemporaryConfigurationServiceContainer;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.data.DataValidatorBuilder;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.exception.ErrorHandler;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.MultiException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.exception.PlatformServiceUnavailableException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.ExternalIdFactory;
import org.apache.fineract.infrastructure.core.service.MathUtil;
import org.apache.fineract.infrastructure.dataqueries.data.EntityTables;
import org.apache.fineract.infrastructure.dataqueries.data.StatusEnum;
import org.apache.fineract.infrastructure.dataqueries.service.EntityDatatableChecksWritePlatformService;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanAcceptTransferBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanAdjustTransactionBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanBalanceChangedBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanChargebackTransactionBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanCloseAsRescheduleBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanCloseBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanDisbursalBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanInitiateTransferBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanInterestRecalculationBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanReassignOfficerBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanRejectTransferBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanRemoveOfficerBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanRescheduledDueCalendarChangeBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanUndoDisbursalBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanUndoLastDisbursalBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanUpdateDisbursementDataBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.LoanWithdrawTransferBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanChargeOffPostBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanChargeOffPreBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanDisbursalTransactionBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanTransactionBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanTransactionInterestPaymentWaiverPostBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanTransactionInterestPaymentWaiverPreBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanTransactionInterestRefundPostBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanUndoChargeOffBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanUndoWrittenOffBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanWaiveInterestBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanWrittenOffPostBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.loan.transaction.LoanWrittenOffPreBusinessEvent;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.holiday.domain.Holiday;
import org.apache.fineract.organisation.holiday.domain.HolidayRepositoryWrapper;
import org.apache.fineract.organisation.holiday.service.HolidayUtil;
import org.apache.fineract.organisation.monetary.domain.Money;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.organisation.staff.domain.Staff;
import org.apache.fineract.organisation.teller.data.CashierTransactionDataValidator;
import org.apache.fineract.organisation.workingdays.domain.WorkingDays;
import org.apache.fineract.organisation.workingdays.domain.WorkingDaysRepositoryWrapper;
import org.apache.fineract.portfolio.account.PortfolioAccountType;
import org.apache.fineract.portfolio.account.data.AccountTransferDTO;
import org.apache.fineract.portfolio.account.data.PortfolioAccountData;
import org.apache.fineract.portfolio.account.domain.AccountAssociationType;
import org.apache.fineract.portfolio.account.domain.AccountAssociations;
import org.apache.fineract.portfolio.account.domain.AccountAssociationsRepository;
import org.apache.fineract.portfolio.account.domain.AccountTransferDetailRepository;
import org.apache.fineract.portfolio.account.domain.AccountTransferDetails;
import org.apache.fineract.portfolio.account.domain.AccountTransferRecurrenceType;
import org.apache.fineract.portfolio.account.domain.AccountTransferStandingInstruction;
import org.apache.fineract.portfolio.account.domain.AccountTransferType;
import org.apache.fineract.portfolio.account.domain.StandingInstructionPriority;
import org.apache.fineract.portfolio.account.domain.StandingInstructionStatus;
import org.apache.fineract.portfolio.account.domain.StandingInstructionType;
import org.apache.fineract.portfolio.account.service.AccountAssociationsReadPlatformService;
import org.apache.fineract.portfolio.account.service.AccountTransfersReadPlatformService;
import org.apache.fineract.portfolio.account.service.AccountTransfersWritePlatformService;
import org.apache.fineract.portfolio.accountdetails.domain.AccountType;
import org.apache.fineract.portfolio.calendar.domain.Calendar;
import org.apache.fineract.portfolio.calendar.domain.CalendarEntityType;
import org.apache.fineract.portfolio.calendar.domain.CalendarInstance;
import org.apache.fineract.portfolio.calendar.domain.CalendarInstanceRepository;
import org.apache.fineract.portfolio.calendar.domain.CalendarRepository;
import org.apache.fineract.portfolio.calendar.domain.CalendarType;
import org.apache.fineract.portfolio.calendar.exception.CalendarParameterUpdateNotSupportedException;
import org.apache.fineract.portfolio.calendar.service.CalendarUtils;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.client.exception.ClientNotActiveException;
import org.apache.fineract.portfolio.collectionsheet.command.CollectionSheetBulkDisbursalCommand;
import org.apache.fineract.portfolio.collectionsheet.command.CollectionSheetBulkRepaymentCommand;
import org.apache.fineract.portfolio.collectionsheet.command.SingleDisbursalCommand;
import org.apache.fineract.portfolio.collectionsheet.command.SingleRepaymentCommand;
import org.apache.fineract.portfolio.comite.service.LoanComiteMembership;
import org.apache.fineract.portfolio.common.domain.PeriodFrequencyType;
import org.apache.fineract.portfolio.group.domain.Group;
import org.apache.fineract.portfolio.group.exception.GroupNotActiveException;
import org.apache.fineract.portfolio.loanaccount.api.LoanApiConstants;
import org.apache.fineract.portfolio.loanaccount.command.LoanUpdateCommand;
import org.apache.fineract.portfolio.loanaccount.data.HolidayDetailDTO;
import org.apache.fineract.portfolio.loanaccount.data.ScheduleGeneratorDTO;
import org.apache.fineract.portfolio.loanaccount.domain.GLIMAccountInfoRepository;
import org.apache.fineract.portfolio.loanaccount.domain.GroupLoanIndividualMonitoringAccount;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.domain.LoanAccountDomainService;
import org.apache.fineract.portfolio.loanaccount.domain.LoanAccountService;
import org.apache.fineract.portfolio.loanaccount.domain.LoanCharge;
import org.apache.fineract.portfolio.loanaccount.domain.LoanDisbursementDetails;
import org.apache.fineract.portfolio.loanaccount.domain.LoanEvent;
import org.apache.fineract.portfolio.loanaccount.domain.LoanLifecycleStateMachine;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRefinancingOperation;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRefinancingSettlement;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallment;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleInstallmentRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepaymentScheduleProcessingWrapper;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanRepositoryWrapper;
import org.apache.fineract.portfolio.loanaccount.domain.LoanSimulationValidator;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.apache.fineract.portfolio.loanaccount.domain.LoanSubStatus;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTermVariationType;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTermVariations;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTopupDetails;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransaction;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRelation;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRelationRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRelationTypeEnum;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionRepository;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransferAmounts;
import org.apache.fineract.portfolio.loanaccount.domain.RefinancingOriginationContext;
import org.apache.fineract.portfolio.loanaccount.domain.RefinancingUndoContext;
import org.apache.fineract.portfolio.loanaccount.domain.SourceExactRepaymentAllocation;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.MoneyHolder;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.TransactionCtx;
import org.apache.fineract.portfolio.loanaccount.domain.transactionprocessor.impl.CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor;
import org.apache.fineract.portfolio.loanaccount.exception.DateMismatchException;
import org.apache.fineract.portfolio.loanaccount.exception.ExceedingTrancheCountException;
import org.apache.fineract.portfolio.loanaccount.exception.InvalidLoanStateTransitionException;
import org.apache.fineract.portfolio.loanaccount.exception.InvalidLoanTransactionTypeException;
import org.apache.fineract.portfolio.loanaccount.exception.InvalidPaidInAdvanceAmountException;
import org.apache.fineract.portfolio.loanaccount.exception.LoanForeclosureException;
import org.apache.fineract.portfolio.loanaccount.exception.LoanMultiDisbursementException;
import org.apache.fineract.portfolio.loanaccount.exception.LoanNotFoundException;
import org.apache.fineract.portfolio.loanaccount.exception.LoanOfficerAssignmentException;
import org.apache.fineract.portfolio.loanaccount.exception.LoanOfficerUnassignmentException;
import org.apache.fineract.portfolio.loanaccount.exception.LoanTransactionNotFoundException;
import org.apache.fineract.portfolio.loanaccount.exception.MultiDisbursementDataNotAllowedException;
import org.apache.fineract.portfolio.loanaccount.exception.MultiDisbursementDataRequiredException;
import org.apache.fineract.portfolio.loanaccount.exception.UndoLastTrancheDisbursementException;
import org.apache.fineract.portfolio.loanaccount.guarantor.service.GuarantorDomainService;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.LoanScheduleModel;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.LoanScheduleModelPeriod;
import org.apache.fineract.portfolio.loanaccount.loanschedule.service.LoanScheduleHistoryWritePlatformService;
import org.apache.fineract.portfolio.loanaccount.mapper.LoanMapper;
import org.apache.fineract.portfolio.loanaccount.rescheduleloan.domain.LoanRescheduleRequest;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanApplicationValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanChargeValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanDownPaymentTransactionValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanOfficerValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanTransactionValidator;
import org.apache.fineract.portfolio.loanaccount.serialization.LoanUpdateCommandFromApiJsonDeserializer;
import org.apache.fineract.portfolio.loanaccount.service.adjustment.LoanAdjustmentParameter;
import org.apache.fineract.portfolio.loanaccount.service.adjustment.LoanAdjustmentService;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProduct;
import org.apache.fineract.portfolio.loanproduct.domain.LoanSupportedInterestRefundTypes;
import org.apache.fineract.portfolio.loanproduct.exception.LinkedAccountRequiredException;
import org.apache.fineract.portfolio.loanproduct.service.LoanEnumerations;
import org.apache.fineract.portfolio.note.domain.Note;
import org.apache.fineract.portfolio.note.domain.NoteRepository;
import org.apache.fineract.portfolio.paymentdetail.domain.PaymentDetail;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDefaultsContext;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDetailWritePlatformService;
import org.apache.fineract.portfolio.repaymentwithpostdatedchecks.domain.PostDatedChecks;
import org.apache.fineract.portfolio.repaymentwithpostdatedchecks.domain.PostDatedChecksRepository;
import org.apache.fineract.portfolio.repaymentwithpostdatedchecks.service.RepaymentWithPostDatedChecksAssembler;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.transfer.api.TransferApiConstants;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@RequiredArgsConstructor
public class LoanWritePlatformServiceJpaRepositoryImpl implements LoanWritePlatformService {

    private final PlatformSecurityContext context;
    private final LoanTransactionValidator loanTransactionValidator;
    private final LoanUpdateCommandFromApiJsonDeserializer loanUpdateCommandFromApiJsonDeserializer;
    private final LoanRepositoryWrapper loanRepositoryWrapper;
    private final LoanAccountDomainService loanAccountDomainService;
    private final NoteRepository noteRepository;
    private final LoanTransactionRepository loanTransactionRepository;
    private final LoanTransactionRelationRepository loanTransactionRelationRepository;
    private final LoanAssembler loanAssembler;
    private final CalendarInstanceRepository calendarInstanceRepository;
    private final PaymentDetailWritePlatformService paymentDetailWritePlatformService;
    private final HolidayRepositoryWrapper holidayRepository;
    private final ConfigurationDomainService configurationDomainService;
    private final WorkingDaysRepositoryWrapper workingDaysRepository;
    private final AccountTransfersWritePlatformService accountTransfersWritePlatformService;
    private final AccountTransfersReadPlatformService accountTransfersReadPlatformService;
    private final AccountAssociationsReadPlatformService accountAssociationsReadPlatformService;
    private final LoanReadPlatformService loanReadPlatformService;
    private final FromJsonHelper fromApiJsonHelper;
    private final CalendarRepository calendarRepository;
    private final LoanScheduleHistoryWritePlatformService loanScheduleHistoryWritePlatformService;
    private final LoanApplicationValidator loanApplicationValidator;
    private final AccountAssociationsRepository accountAssociationRepository;
    private final AccountTransferDetailRepository accountTransferDetailRepository;
    private final BusinessEventNotifierService businessEventNotifierService;
    private final GuarantorDomainService guarantorDomainService;
    private final LoanUtilService loanUtilService;
    private final EntityDatatableChecksWritePlatformService entityDatatableChecksWritePlatformService;
    private final CodeValueRepositoryWrapper codeValueRepository;
    private final CashierTransactionDataValidator cashierTransactionDataValidator;
    private final org.apache.fineract.organisation.teller.service.LoanCashierMovementService loanCashierMovements;
    private final GLIMAccountInfoRepository glimRepository;
    private final LoanRepository loanRepository;
    private final RepaymentWithPostDatedChecksAssembler repaymentWithPostDatedChecksAssembler;
    private final PostDatedChecksRepository postDatedChecksRepository;
    private final LoanRepaymentScheduleInstallmentRepository loanRepaymentScheduleInstallmentRepository;
    private final LoanLifecycleStateMachine loanLifecycleStateMachine;
    private final LoanAccountLockService loanAccountLockService;
    private final ExternalIdFactory externalIdFactory;
    private final LoanAccrualTransactionBusinessEventService loanAccrualTransactionBusinessEventService;
    private final ErrorHandler errorHandler;
    private final LoanDownPaymentHandlerService loanDownPaymentHandlerService;
    private final LoanTransactionAssembler loanTransactionAssembler;
    private final LoanAccrualsProcessingService loanAccrualsProcessingService;
    private final LoanOfficerValidator loanOfficerValidator;
    private final LoanDownPaymentTransactionValidator loanDownPaymentTransactionValidator;
    private final LoanDisbursementService loanDisbursementService;
    private final LoanScheduleService loanScheduleService;
    private final LoanChargeValidator loanChargeValidator;
    private final LoanSimulationValidator loanSimulationValidator;
    private final LoanOfficerService loanOfficerService;
    private final ReprocessLoanTransactionsService reprocessLoanTransactionsService;
    private final LoanAccountService loanAccountService;
    private final LoanJournalEntryPoster journalEntryPoster;
    private final LoanRefinancingSurplusService refinancingSurplusService;
    private final LoanRefinancingOperationService refinancingOperationService;
    private final LoanDisbursalReversalService disbursalReversalService;
    private final LoanAdjustmentService loanAdjustmentService;
    private final LoanMapper loanMapper;
    private final LoanTransactionProcessingService loanTransactionProcessingService;
    private final LoanBalanceService loanBalanceService;
    private final LoanTransactionService loanTransactionService;
    private final LoanChargeService loanChargeService;
    private final AccountingCutoffMigrationValidationService accountingCutoffMigrationValidationService;
    private final LoanOriginalApprovalSubmissionSnapshotHelper loanOriginalApprovalSubmissionSnapshotHelper;
    private final JdbcTemplate jdbcTemplate;

    @Transactional
    @Override
    public CommandProcessingResult disburseGLIMLoan(final Long loanId, final JsonCommand command) {
        final Long parentLoanId = loanId;
        GroupLoanIndividualMonitoringAccount parentLoan = glimRepository.findById(parentLoanId).orElseThrow();
        List<Loan> childLoans = this.loanRepository.findByGlimId(loanId);
        CommandProcessingResult result = null;
        int count = 0;
        for (Loan loan : childLoans) {
            result = disburseLoan(loan.getId(), command, false);
            if (result.getLoanId() != null) {
                count++;
                // if all the child loans are approved, mark the parent loan as
                // approved
                if (count == parentLoan.getChildAccountsCount()) {
                    parentLoan.setLoanStatus(LoanStatus.ACTIVE.getValue());
                    glimRepository.save(parentLoan);
                }
            }
        }
        return result;
    }

    @Override
    public CommandProcessingResult disburseLoan(Long loanId, JsonCommand command, Boolean isAccountTransfer) {
        return disburseLoanInternal(loanId, command, isAccountTransfer, false, false);
    }

    @Transactional
    @Override
    public CommandProcessingResult disburseLoan(final Long loanId, final JsonCommand command, Boolean isAccountTransfer,
            Boolean isWithoutAutoPayment) {
        return disburseLoanInternal(loanId, command, isAccountTransfer, isWithoutAutoPayment, false);
    }

    @Transactional
    @Override
    public CommandProcessingResult disburseSourceExactTopupLoan(final Long loanId, final JsonCommand command) {
        return disburseLoanInternal(loanId, command, false, false, true);
    }

    private CommandProcessingResult disburseLoanInternal(final Long loanId, final JsonCommand command, final Boolean isAccountTransfer,
            final Boolean isWithoutAutoPayment, final boolean sourceExactTopup) {
        Loan loan = loanAssembler.assembleFrom(loanId);
        if (!sourceExactTopup) {
            disbursalReversalService.assertNativeFundingAvailable(loan);
        }
        if (sourceExactTopup || !loan.isTopup()) {
            return performDisbursement(loanId, command, isAccountTransfer, isWithoutAutoPayment, sourceExactTopup);
        }
        loanTransactionValidator.validateDisbursement(command, isAccountTransfer, loanId);
        boolean retained = Boolean.TRUE
                .equals(command.booleanObjectValueOfParameterNamed(LoanApiConstants.applyRefinancingSurplusAsRepayment));
        LocalDate date = command.localDateValueOfParameterNamed("actualDisbursementDate");
        var start = refinancingOperationService.begin(loan, isAccountTransfer, retained, date);
        try (var accounting = RefinancingJournalContext.open(loanId, refinancingOperationService.operationLoanIds(loan), date);
                var origination = RefinancingOriginationContext.open(loanId)) {
            CommandProcessingResult result = performDisbursement(loanId, command, isAccountTransfer, isWithoutAutoPayment, false);
            refinancingOperationService.complete(start, loan, accounting);
            return result;
        }
    }

    private CommandProcessingResult performDisbursement(final Long loanId, final JsonCommand command, final Boolean isAccountTransfer,
            final Boolean isWithoutAutoPayment, final boolean sourceExactTopup) {
        if (sourceExactTopup) {
            loanTransactionValidator.validateSourceExactTopupDisbursement(command, loanId);
        } else {
            loanTransactionValidator.validateDisbursement(command, isAccountTransfer, loanId);
        }

        Loan loan = loanAssembler.assembleFrom(loanId);
        if (SourceExactRefinancingRepairContext.isActive()
                && (loan.getExternalId().isEmpty() || !isSourceExactScheduleExternalId(loan.getExternalId().getValue()))) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.successor.invalid",
                    "Historical refinancing requires an Arissto successor loan");
        }
        final boolean applyRefinancingSurplus = Boolean.TRUE
                .equals(command.booleanObjectValueOfParameterNamed(LoanApiConstants.applyRefinancingSurplusAsRepayment));
        refinancingSurplusService.validateRequest(loan, applyRefinancingSurplus, sourceExactTopup);
        if (applyRefinancingSurplus && !canDisburse(loan)) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.refinancing.surplus.requires.disbursement",
                    "Retained refinancing proceeds require a loan eligible for disbursement");
        }
        initializeLegacySourceExactRefinancing(loan, command, sourceExactTopup);

        if (loan.loanProduct().isDisallowExpectedDisbursements()) {
            List<LoanDisbursementDetails> filteredList = loan.getDisbursementDetails().stream()
                    .filter(disbursementDetails -> disbursementDetails.actualDisbursementDate() == null).toList();
            // Check whether a new LoanDisbursementDetails is required
            if (filteredList.isEmpty()) {
                // create artificial 'tranche/expected disbursal' as current disburse code expects it for
                // multi-disbursal products
                final LocalDate artificialExpectedDate = loan.getExpectedDisbursedOnLocalDate();
                LoanDisbursementDetails disbursementDetail = new LoanDisbursementDetails(artificialExpectedDate, null,
                        loan.getDisbursedAmount(), null, false);
                disbursementDetail.updateLoan(loan);
                loan.getAllDisbursementDetails().add(disbursementDetail);
            }
        }

        final LocalDate nextPossibleRepaymentDate = loan.getNextPossibleRepaymentDateForRescheduling();
        final LocalDate rescheduledRepaymentDate = command.localDateValueOfParameterNamed("adjustRepaymentDate");
        final LocalDate actualDisbursementDate = command.localDateValueOfParameterNamed("actualDisbursementDate");
        if (!loan.isMultiDisburmentLoan()) {
            loan.setActualDisbursementDate(actualDisbursementDate);
        }

        // validate actual disbursement date against meeting date
        ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, null);

        businessEventNotifierService.notifyPreBusinessEvent(new LoanDisbursalBusinessEvent(loan));

        final AppUser currentUser = getAppUserIfPresent();
        final Map<String, Object> changes = new LinkedHashMap<>();

        final PaymentDetail paymentDetail = disbursalPaymentDetail(loan, command, changes, isAccountTransfer);
        validateConfiguredDisbursalMethod(loan, paymentDetail);
        Long committeeCashierId = disbursalReversalService.fundingCashierId(loan,
                command.bigDecimalValueOfParameterNamed("transactionAmount"));
        final var cashierSelection = !isAccountTransfer && !sourceExactTopup && !RefinancingJournalContext.isOrigination(loanId)
                && !applyRefinancingSurplus
                        ? loanCashierMovements.prepare(loan, paymentDetail,
                                committeeCashierId == null ? command.longValueOfParameterNamed("cashierId") : committeeCashierId,
                                actualDisbursementDate, true)
                        : null;
        if (committeeCashierId != null && command.longValueOfParameterNamed("cashierId") != null
                && !committeeCashierId.equals(command.longValueOfParameterNamed("cashierId"))) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.cashier.committee.mismatch",
                    "Use the session that received the committee funds");
        }
        if (committeeCashierId != null && (paymentDetail == null || paymentDetail.getPaymentType() == null
                || !Boolean.TRUE.equals(paymentDetail.getPaymentType().getIsCashPayment()))) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.committee.custody.cash.payment.required",
                    "Committee-funded disbursement must use the receiving cashier and a cash payment type");
        }
        final BigDecimal committeeNetCash = committeeCashierId == null ? null : loan.getNetDisbursalAmount();
        final boolean isPaymentTypeApplicableForDisbursementCharge = configurationDomainService
                .isPaymentTypeApplicableForDisbursementCharge();

        // Recalculate first repayment date based in actual disbursement date.
        updateLoanCounters(loan, actualDisbursementDate);
        Money amountBeforeAdjust = loan.getPrincipal();
        final Locale locale = command.extractLocale();
        final DateTimeFormatter fmt = DateTimeFormatter.ofPattern(command.dateFormat()).withLocale(locale);

        LoanTransaction surplusDisbursement = null;
        Money surplusRepaymentAmount = Money.zero(loan.getCurrency());
        if (canDisburse(loan)) {
            // Get netDisbursalAmount from disbursal screen field.
            final BigDecimal netDisbursalAmount = command
                    .bigDecimalValueOfParameterNamed(LoanApiConstants.disbursementNetDisbursalAmountParameterName);
            if (netDisbursalAmount != null) {
                loan.setNetDisbursalAmount(netDisbursalAmount);
            }
            Money disburseAmount = loanDisbursementService.adjustDisburseAmount(loan, command, actualDisbursementDate);
            Money amountToDisburse = disburseAmount.copy();
            boolean recalculateSchedule = amountBeforeAdjust.isNotEqualTo(loan.getPrincipal());
            final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

            if (loan.isTopup() && loan.getClientId() != null) {
                final Map<Long, SourceExactRefinancingSettlement> sourceExactSettlements = sourceExactTopup
                        ? sourceExactRefinancingSettlementsFrom(command, loan)
                        : Map.of();
                if (SourceExactRefinancingRepairContext.isActive() && sourceExactSettlements.values().stream()
                        .noneMatch(settlement -> "PARTIAL_PAYDOWN".equals(settlement.settlementType()))) {
                    throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.partial.required",
                            "Historical refinancing repair requires a partial predecessor settlement");
                }
                final List<Long> predecessorIds = sourceExactTopup ? sourceExactSettlements.keySet().stream().sorted().toList()
                        : loan.getTopupLoanDetails().getLoanIdsToClose();
                final List<Loan> lockedPredecessors = loanRepository.findAllByIdForRefinancingUpdate(predecessorIds);
                if (lockedPredecessors.size() != predecessorIds.size()) {
                    throw new GeneralPlatformDomainRuleException("error.msg.loan.refinancing.predecessor.missing",
                            "One or more predecessor loans no longer exist");
                }
                final Set<Long> legacyCrossClientPredecessorIds = sourceExactSettlements.values().stream()
                        .filter(SourceExactRefinancingSettlement::legacyCrossClient)
                        .map(SourceExactRefinancingSettlement::predecessorLoanId).collect(java.util.stream.Collectors.toSet());
                validateLegacyCrossClientMarkers(loan, lockedPredecessors, legacyCrossClientPredecessorIds);
                if (SourceExactRefinancingRepairContext.isActive()) {
                    validateHistoricalRefinancingTarget(command, lockedPredecessors, actualDisbursementDate, Set.of());
                }
                final Map<Long, BigDecimal> quotedSettlements = sourceExactTopup
                        ? loanApplicationValidator.validateSourceExactRefinancingLoans(loan, actualDisbursementDate,
                                legacyCrossClientPredecessorIds)
                        : loanApplicationValidator.validateRefinancingLoans(loan, actualDisbursementDate);
                final Map<Long, Loan> lockedPredecessorsById = lockedPredecessors.stream()
                        .collect(java.util.stream.Collectors.toMap(Loan::getId, predecessor -> predecessor));
                if (sourceExactTopup) {
                    for (SourceExactRefinancingSettlement settlement : sourceExactSettlements.values()) {
                        if ("PARTIAL_PAYDOWN".equals(settlement.settlementType())) {
                            loan.getTopupLoanDetails().addSourceExactSettlement(settlement.predecessorLoanId(),
                                    settlement.settlementType());
                        }
                    }
                }
                BigDecimal settlementTotal = BigDecimal.ZERO;
                for (LoanRefinancingSettlement settlement : loan.getTopupLoanDetails().getSettlements()) {
                    final Long predecessorLoanId = settlement.getLoanIdToClose();
                    final SourceExactRefinancingSettlement sourceExactSettlement = sourceExactSettlements.get(predecessorLoanId);
                    final BigDecimal settlementAmount;
                    final SourceExactRepaymentAllocation allocation;
                    final ExternalId repaymentExternalId;
                    final ExternalId transferExternalId;
                    if (sourceExactTopup) {
                        if (sourceExactSettlement == null) {
                            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.settlement.missing",
                                    "No source-exact settlement was supplied for predecessor loan %s", predecessorLoanId);
                        }
                        allocation = sourceExactSettlement.allocation();
                        settlementAmount = allocation.total();
                        repaymentExternalId = sourceExactSettlement.repaymentExternalId();
                        transferExternalId = sourceExactSettlement.transferExternalId();
                    } else {
                        settlementAmount = quotedSettlements.get(predecessorLoanId);
                        allocation = null;
                        repaymentExternalId = ExternalId.empty();
                        transferExternalId = ExternalId.empty();
                    }
                    settlementTotal = settlementTotal.add(settlementAmount);
                    disburseLoanToLoan(loan, command, settlement, settlementAmount, repaymentExternalId, transferExternalId, allocation,
                            sourceExactSettlement == null ? null : sourceExactSettlement.feeChargeExternalId());
                    if (sourceExactSettlement != null && sourceExactSettlement.legacyCrossClient()) {
                        settlement.recordLegacyCrossClientEvidence(sourceExactSettlement.authorizationBasis(),
                                sourceExactSettlement.sourceSystem(), sourceExactSettlement.sourceLiquidationId(),
                                sourceExactSettlement.sourcePayoffMovementId(), sourceExactSettlement.sourceOperatorId(),
                                sourceExactSettlement.sourcePayoffDate(), lockedPredecessorsById.get(predecessorLoanId).getClientId(),
                                loan.getClientId());
                    }
                }
                if (SourceExactRefinancingRepairContext.isActive()) {
                    final Set<String> insertedPayoffs = sourceExactSettlements.values().stream()
                            .map(settlement -> settlement.repaymentExternalId().getValue()).collect(java.util.stream.Collectors.toSet());
                    validateHistoricalRefinancingTarget(command, lockedPredecessors, actualDisbursementDate, insertedPayoffs);
                }
                if (settlementTotal.compareTo(disburseAmount.getAmount()) > 0) {
                    throw new GeneralPlatformDomainRuleException("error.msg.loan.refinancing.settlements.must.not.exceed.disbursement",
                            "Refinancing settlements %s must not exceed the successor disbursement amount %s", settlementTotal,
                            disburseAmount.getAmount());
                }
                amountToDisburse = disburseAmount.minus(settlementTotal);
                loan.getTopupLoanDetails().setTopupAmount(settlementTotal);
            } else if (sourceExactTopup) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.topup.requires.topup.loan",
                        "Source-exact top-up disbursement requires a native top-up loan");
            }

            if (applyRefinancingSurplus) {
                final BigDecimal charges = loanChargeService.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(loan,
                        actualDisbursementDate);
                surplusRepaymentAmount = refinancingSurplusService.repaymentAmount(amountToDisburse, charges);
                surplusDisbursement = refinancingSurplusService.createDisbursement(loan, surplusRepaymentAmount, actualDisbursementDate,
                        txnExternalId);
                // Charges keep their existing fund-source accounting. Only available proceeds use the transfer clearing
                // account.
                amountToDisburse = Money.of(loan.getCurrency(), charges);
            }
            LoanTransaction disbursementTransaction = null;
            if (isAccountTransfer && !applyRefinancingSurplus) {
                Money savingsAmount = amountToDisburse;
                if (RefinancingJournalContext.isOrigination(loanId)) {
                    BigDecimal charges = loanChargeService.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(loan,
                            actualDisbursementDate);
                    savingsAmount = refinancingSurplusService.repaymentAmount(amountToDisburse, charges);
                    if (charges.signum() > 0) {
                        LoanTransaction chargeFunded = LoanTransaction.disbursement(loan, Money.of(loan.getCurrency(), charges),
                                paymentDetail, actualDisbursementDate, ExternalId.generate(), loan.getTotalOverpaidAsMoney());
                        chargeFunded.updateLoan(loan);
                        loan.addLoanTransaction(chargeFunded);
                        loanTransactionRepository.saveAndFlush(chargeFunded);
                        journalEntryPoster.postJournalEntriesForLoanTransaction(chargeFunded, false, false);
                    }
                }
                if (savingsAmount.isGreaterThanZero()) {
                    disburseLoanToSavings(loan, command, savingsAmount, paymentDetail);
                }
            } else if (!loan.isTopup() || amountToDisburse.isGreaterThanZero()) {
                disbursementTransaction = LoanTransaction.disbursement(loan, amountToDisburse, paymentDetail, actualDisbursementDate,
                        applyRefinancingSurplus && surplusDisbursement != null ? ExternalId.generate() : txnExternalId,
                        loan.getTotalOverpaidAsMoney());
                disbursementTransaction.updateLoan(loan);
                if (committeeCashierId != null) {
                    disbursementTransaction.setCashierId(committeeCashierId);
                }
                loan.addLoanTransaction(disbursementTransaction);
                loanTransactionRepository.saveAndFlush(disbursementTransaction);
                if (committeeCashierId != null) {
                    disbursalReversalService.captureCashDisbursal(loan, disbursementTransaction, committeeCashierId);
                }
                journalEntryPoster.postJournalEntriesForLoanTransaction(disbursementTransaction, false, false);
            }
            if (loan.getRepaymentScheduleInstallments().isEmpty()) {
                /*
                 * If no schedule, generate one (applicable to non-tranche multi-disbursal loans)
                 */
                recalculateSchedule = true;
            }

            final boolean scheduleRevisionRequired = regenerateScheduleOnDisbursement(command, loan, recalculateSchedule,
                    scheduleGeneratorDTO, nextPossibleRepaymentDate, rescheduledRepaymentDate);
            boolean downPaymentEnabled = loan.getLoanProductRelatedDetail().isEnableDownPayment();
            if (loan.isInterestBearingAndInterestRecalculationEnabled() || downPaymentEnabled) {
                createAndSaveLoanScheduleArchive(loan, scheduleGeneratorDTO);
            }
            disburseLoan(command, isPaymentTypeApplicableForDisbursementCharge, paymentDetail, loan, currentUser, changes,
                    scheduleGeneratorDTO, !scheduleRevisionRequired && loan.isEarlyDisbursementBeforeExpected(actualDisbursementDate));
            final BigDecimal totalDueAtDisbursement = loanChargeService.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(loan,
                    actualDisbursementDate);
            if (applyRefinancingSurplus && amountToDisburse.getAmount().compareTo(totalDueAtDisbursement) != 0) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.refinancing.surplus.charges.changed",
                        "Disbursement charges changed while calculating the retained refinancing proceeds");
            }
            final BigDecimal netBeforeCommitteeCash = amountToDisburse.getAmount().subtract(totalDueAtDisbursement);
            loan.setNetDisbursalAmount(committeeNetCash == null
                    ? loanChargeService.netAfterAvailableToDisburseCharges(netBeforeCommitteeCash, loan, actualDisbursementDate)
                    : committeeNetCash);

            if (disbursementTransaction != null && cashierSelection != null) {
                loanTransactionRepository.saveAndFlush(disbursementTransaction);
                loanCashierMovements.capture(cashierSelection, disbursementTransaction, loan.getNetDisbursalAmount());
                loanTransactionRepository.saveAndFlush(disbursementTransaction);
            }

            loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);

            LocalDate firstInstallmentDueDate = loan.fetchRepaymentScheduleInstallment(1).getDueDate();
            if (loan.isInterestBearingAndInterestRecalculationEnabled()
                    && (DateUtils.isBeforeBusinessDate(firstInstallmentDueDate) || loan.isDisbursementMissed())) {
                loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
            }

            if (loan.isAutoRepaymentForDownPaymentEnabled() && !isWithoutAutoPayment) {
                // updating linked savings account for auto down payment transaction for disbursement to savings account
                if (isAccountTransfer && loan.shouldCreateStandingInstructionAtDisbursement()) {
                    final PortfolioAccountData linkedSavingsAccountData = this.accountAssociationsReadPlatformService
                            .retriveLoanLinkedAssociation(loanId);
                    final SavingsAccount fromSavingsAccount = null;
                    final boolean isRegularTransaction = true;
                    final boolean isExceptionForBalanceCheck = false;

                    BigDecimal disbursedAmountPercentageForDownPayment = loan.getLoanRepaymentScheduleDetail()
                            .getDisbursedAmountPercentageForDownPayment();
                    Money downPaymentMoney = Money.of(loan.getCurrency(),
                            MathUtil.percentageOf(amountToDisburse.getAmount(), disbursedAmountPercentageForDownPayment, 19));
                    if (loan.getLoanProductRelatedDetail().getInstallmentAmountInMultiplesOf() != null) {
                        downPaymentMoney = Money.roundToMultiplesOf(downPaymentMoney,
                                loan.getLoanProductRelatedDetail().getInstallmentAmountInMultiplesOf());
                    }
                    final AccountTransferDTO accountTransferDTO = new AccountTransferDTO(actualDisbursementDate,
                            downPaymentMoney.getAmount(), PortfolioAccountType.SAVINGS, PortfolioAccountType.LOAN,
                            linkedSavingsAccountData.getId(), loan.getId(),
                            "To loan " + loan.getAccountNumber() + " from savings " + linkedSavingsAccountData.getAccountNo()
                                    + " Standing instruction transfer ",
                            locale, fmt, null, null, LoanTransactionType.DOWN_PAYMENT.getValue(), null, null,
                            AccountTransferType.LOAN_DOWN_PAYMENT.getValue(), null, null, ExternalId.empty(), null, null,
                            fromSavingsAccount, isRegularTransaction, isExceptionForBalanceCheck);
                    this.accountTransfersWritePlatformService.transferFunds(accountTransferDTO);
                } else {
                    loanDownPaymentHandlerService.handleDownPayment(scheduleGeneratorDTO, command, disbursementTransaction, loan);
                    loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
                    if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
                        loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
                    }
                }
            }
        }
        if (!changes.isEmpty()) {
            loan.updateLoanScheduleDependentDerivedFields();
            loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);

            createNote(loan, command, changes);
            // auto create standing instruction
            createStandingInstruction(loan);
        }

        final Set<LoanCharge> loanCharges = loan.getActiveCharges();
        final Map<Long, BigDecimal> disBuLoanCharges = new HashMap<>();
        for (final LoanCharge loanCharge : loanCharges) {
            if (loanCharge.isDueAtDisbursement() && loanCharge.getChargePaymentMode().isPaymentModeAccountTransfer()
                    && loanCharge.isChargePending()) {
                disBuLoanCharges.put(loanCharge.getId(), loanCharge.amountOutstanding());
            }
        }

        for (final Map.Entry<Long, BigDecimal> entrySet : disBuLoanCharges.entrySet()) {
            final PortfolioAccountData savingAccountData = this.accountAssociationsReadPlatformService.retriveLoanLinkedAssociation(loanId);
            final SavingsAccount fromSavingsAccount = null;
            final boolean isRegularTransaction = true;
            final boolean isExceptionForBalanceCheck = false;
            final AccountTransferDTO accountTransferDTO = new AccountTransferDTO(actualDisbursementDate, entrySet.getValue(),
                    PortfolioAccountType.SAVINGS, PortfolioAccountType.LOAN, savingAccountData.getId(), loanId, "Loan Charge Payment",
                    locale, fmt, null, null, LoanTransactionType.REPAYMENT_AT_DISBURSEMENT.getValue(), entrySet.getKey(), null,
                    AccountTransferType.CHARGE_PAYMENT.getValue(), null, null, ExternalId.empty(), null, null, fromSavingsAccount,
                    isRegularTransaction, isExceptionForBalanceCheck);
            this.accountTransfersWritePlatformService.transferFunds(accountTransferDTO);
        }
        if (applyRefinancingSurplus) {
            final LoanTransaction surplusRepayment = refinancingSurplusService.applyRepayment(loan, surplusDisbursement,
                    surplusRepaymentAmount, actualDisbursementDate, locale, fmt);
            loan.setNetDisbursalAmount(BigDecimal.ZERO);
            changes.put(LoanApiConstants.applyRefinancingSurplusAsRepayment, true);
            changes.put("refinancingSurplusRepaymentAmount", surplusRepaymentAmount.getAmount());
            if (surplusRepayment != null) {
                changes.put("refinancingSurplusRepaymentTransactionId", surplusRepayment.getId());
            }
            changes.put(PARAM_STATUS, LoanEnumerations.status(loan.getLoanStatus()));
            saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
        }
        updateRecurringCalendarDatesForInterestRecalculation(loan);
        loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan, loan.isInterestBearingAndInterestRecalculationEnabled(),
                true);
        this.loanAccountDomainService.setLoanDelinquencyTag(loan, DateUtils.getBusinessLocalDate());

        // Post Dated Checks
        if (command.parameterExists("postDatedChecks")) {
            // get repayment with post dates checks to update
            Set<PostDatedChecks> postDatedChecks = this.repaymentWithPostDatedChecksAssembler.fromParsedJson(command.json(), loan);
            updatePostDatedChecks(postDatedChecks);
        }

        businessEventNotifierService.notifyPostBusinessEvent(new LoanDisbursalBusinessEvent(loan));

        Long disbursalTransactionId = null;
        ExternalId disbursalTransactionExternalId = null;

        if (!isAccountTransfer) {
            // If accounting is not periodic accrual, the last transaction might be the accrual not the disbursement
            LoanTransaction disbursalTransaction = Lists.reverse(loan.getLoanTransactions()).stream()
                    .filter(e -> LoanTransactionType.DISBURSEMENT.equals(e.getTypeOf())).findFirst().orElseThrow();
            disbursalTransactionId = disbursalTransaction.getId();
            disbursalTransactionExternalId = disbursalTransaction.getExternalId();
            businessEventNotifierService.notifyPostBusinessEvent(new LoanDisbursalTransactionBusinessEvent(disbursalTransaction));
        }

        businessEventNotifierService.notifyPostBusinessEvent(new LoanBalanceChangedBusinessEvent(loan));

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(loan.getId()) //
                .withEntityExternalId(loan.getExternalId()) //
                .withSubEntityId(disbursalTransactionId) //
                .withSubEntityExternalId(disbursalTransactionExternalId) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes) //
                .build();
    }

    private void createNote(Loan loan, JsonCommand command, Map<String, Object> changes) {
        String noteText = command.stringValueOfParameterNamed("note");
        var reversal = LoanDisbursalReversalContext.current();
        if (reversal != null && reversal.appliesTo(loan.getId())) {
            changes.put("reversalDate", reversal.date().toString());
            if (reversal.recoveryProofId() != null) {
                changes.put("recoveryProofId", reversal.recoveryProofId());
                this.noteRepository.save(Note.loanNote(loan, "Optional recovery proof: loan receipt #" + reversal.recoveryProofId()));
            }
            String recoveryReference = command.stringValueOfParameterNamed("recoveryReference");
            if (StringUtils.isNotBlank(recoveryReference)) {
                changes.put("recoveryReference", recoveryReference);
            }
            // Keep the operator note within its existing 1000-character column; store evidence separately.
            this.noteRepository.save(Note.loanNote(loan, "Reversal date: " + reversal.date()
                    + (StringUtils.isNotBlank(recoveryReference) ? "; funds recovered reference: " + recoveryReference : "")));
        }
        if (StringUtils.isNotBlank(noteText)) {
            changes.put("note", noteText);
            final Note note = Note.loanNote(loan, noteText);
            this.noteRepository.save(note);
        }
    }

    private void disburseLoan(JsonCommand command, boolean isPaymentTypeApplicableForDisbursementCharge, PaymentDetail paymentDetail,
            Loan loan, AppUser currentUser, Map<String, Object> changes, ScheduleGeneratorDTO scheduleGeneratorDTO,
            boolean preserveApprovedSchedule) {
        final PaymentDetail paymentDetail1 = isPaymentTypeApplicableForDisbursementCharge ? paymentDetail : null;
        final LocalDate actualDisbursementDate1 = command.localDateValueOfParameterNamed(ACTUAL_DISBURSEMENT_DATE);

        loan.setDisbursedBy(currentUser);
        loan.updateLoanScheduleDependentDerivedFields();

        changes.put(Loan.LOCALE, command.locale());
        changes.put(Loan.DATE_FORMAT, command.dateFormat());
        changes.put(ACTUAL_DISBURSEMENT_DATE, command.stringValueOfParameterNamed(ACTUAL_DISBURSEMENT_DATE));

        boolean disbursementMissedParam = loan.isDisbursementMissed();
        LocalDate firstInstallmentDueDate = loan.fetchRepaymentScheduleInstallment(1).getDueDate();
        if (!preserveApprovedSchedule) {
            if ((loan.isCumulativeSchedule() && loan.isInterestBearingAndInterestRecalculationEnabled()
                    && (DateUtils.isBeforeBusinessDate(firstInstallmentDueDate) || disbursementMissedParam))) {
                loanScheduleService.regenerateRepaymentScheduleWithInterestRecalculation(loan, scheduleGeneratorDTO);
            } else {
                loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
            }
        }

        loan.updateSummaryWithTotalFeeChargesDueAtDisbursement(loan.deriveSumTotalOfChargesDueAtDisbursement());
        loan.updateLoanRepaymentPeriodsDerivedFields(actualDisbursementDate1);
        loanTransactionValidator.validateActivityNotBeforeClientOrGroupTransferDate(loan, LoanEvent.LOAN_DISBURSED,
                actualDisbursementDate1);
        loanDisbursementService.handleDisbursementTransaction(loan, actualDisbursementDate1, paymentDetail1);
        loanBalanceService.updateLoanSummaryDerivedFields(loan);
        final Money interestApplied = Money.of(loan.getCurrency(), loan.getSummary().getTotalInterestCharged());

        /*
         * Add an interest applied transaction of the interest is accrued upfront (Up front accrual), no accounting or
         * cash based accounting is selected
         */
        if (((loan.isMultiDisburmentLoan() && loan.getDisbursedLoanDisbursementDetails().size() == 1) || !loan.isMultiDisburmentLoan())
                && loan.isNoneOrCashOrUpfrontAccrualAccountingEnabledOnLoanProduct() && interestApplied.isGreaterThanZero()) {
            ExternalId externalId = ExternalId.empty();
            if (TemporaryConfigurationServiceContainer.isExternalIdAutoGenerationEnabled()) {
                externalId = ExternalId.generate();
            }
            final LocalDate interestAppliedDate = loan.isEarlyDisbursementBeforeExpected(actualDisbursementDate1)
                    ? loan.getRepaymentScheduleStartDate()
                    : actualDisbursementDate1;
            final LoanTransaction interestAppliedTransaction = LoanTransaction.accrueInterest(loan.getOffice(), loan, interestApplied,
                    interestAppliedDate, externalId);
            loan.addLoanTransaction(interestAppliedTransaction);
            loanTransactionRepository.saveAndFlush(interestAppliedTransaction);
            journalEntryPoster.postJournalEntriesForLoanTransaction(interestAppliedTransaction, false, false);
        }

        if (loan.getLoanProduct().isMultiDisburseLoan() || loan.isProgressiveSchedule()) {
            final List<LoanTransaction> allNonContraTransactionsPostDisbursement = loanTransactionRepository
                    .findNonReversedTransactionsForReprocessingByLoan(loan);
            if (!allNonContraTransactionsPostDisbursement.isEmpty()) {
                reprocessLoanTransactionsService.reprocessTransactions(loan);
            }
            loanBalanceService.updateLoanSummaryDerivedFields(loan);
        }

        loanLifecycleStateMachine.transition(LoanEvent.LOAN_DISBURSED, loan);
        changes.put(PARAM_STATUS, LoanEnumerations.status(loan.getLoanStatus()));
    }

    private void updatePostDatedChecks(Set<PostDatedChecks> postDatedChecks) {
        this.postDatedChecksRepository.saveAll(postDatedChecks);
    }

    private void createAndSaveLoanScheduleArchive(final Loan loan, ScheduleGeneratorDTO scheduleGeneratorDTO) {
        LoanRescheduleRequest loanRescheduleRequest = null;
        LoanScheduleModel loanScheduleModel = loanMapper.regenerateScheduleModel(scheduleGeneratorDTO, loan);
        List<LoanRepaymentScheduleInstallment> installments = retrieveRepaymentScheduleFromModel(loanScheduleModel);
        this.loanScheduleHistoryWritePlatformService.createAndSaveLoanScheduleArchive(installments, loan, loanRescheduleRequest);
    }

    /**
     * create standing instruction for disbursed loan
     *
     * @param loan
     *            the disbursed loan
     **/
    private void createStandingInstruction(Loan loan) {

        if (loan.shouldCreateStandingInstructionAtDisbursement()) {
            AccountAssociations accountAssociations = this.accountAssociationRepository.findByLoanIdAndType(loan.getId(),
                    AccountAssociationType.LINKED_ACCOUNT_ASSOCIATION.getValue());

            if (accountAssociations != null) {

                SavingsAccount linkedSavingsAccount = accountAssociations.linkedSavingsAccount();

                // name is auto-generated
                final String name = "To loan " + loan.getAccountNumber() + " from savings " + linkedSavingsAccount.getAccountNumber();
                final Office fromOffice = loan.getOffice();
                final Client fromClient = loan.getClient();
                final Office toOffice = loan.getOffice();
                final Client toClient = loan.getClient();
                final Integer priority = StandingInstructionPriority.MEDIUM.getValue();
                final Integer transferType = AccountTransferType.LOAN_REPAYMENT.getValue();
                final Integer instructionType = StandingInstructionType.DUES.getValue();
                final Integer status = StandingInstructionStatus.ACTIVE.getValue();
                final Integer recurrenceType = AccountTransferRecurrenceType.AS_PER_DUES.getValue();
                final LocalDate validFrom = DateUtils.getBusinessLocalDate();

                AccountTransferDetails accountTransferDetails = AccountTransferDetails.savingsToLoanTransfer(fromOffice, fromClient,
                        linkedSavingsAccount, toOffice, toClient, loan, transferType);

                AccountTransferStandingInstruction accountTransferStandingInstruction = AccountTransferStandingInstruction.create(
                        accountTransferDetails, name, priority, instructionType, status, null, validFrom, null, recurrenceType, null, null,
                        null);
                accountTransferDetails.updateAccountTransferStandingInstruction(accountTransferStandingInstruction);

                this.accountTransferDetailRepository.save(accountTransferDetails);
            }
        }
    }

    private void updateRecurringCalendarDatesForInterestRecalculation(final Loan loan) {

        if (loan.isInterestBearingAndInterestRecalculationEnabled()
                && loan.loanInterestRecalculationDetails().getRestFrequencyType().isSameAsRepayment()) {
            final CalendarInstance calendarInstanceForInterestRecalculation = this.calendarInstanceRepository
                    .findByEntityIdAndEntityTypeIdAndCalendarTypeId(loan.loanInterestRecalculationDetailId(),
                            CalendarEntityType.LOAN_RECALCULATION_REST_DETAIL.getValue(), CalendarType.COLLECTION.getValue());

            Calendar calendarForInterestRecalculation = calendarInstanceForInterestRecalculation.getCalendar();
            calendarForInterestRecalculation.updateStartAndEndDate(loan.getDisbursementDate(), loan.getMaturityDate());
            this.calendarRepository.save(calendarForInterestRecalculation);
        }

    }

    private Loan saveAndFlushLoanWithDataIntegrityViolationChecks(final Loan loan) {
        /*
         * Due to the "saveAndFlushLoanWithDataIntegrityViolationChecks" method the loan is saved and flushed in the
         * middle of the transaction. EclipseLink is in some situations are saving inconsistently the newly created
         * associations, like the newly created repayment schedule installments. The save and flush cannot be removed
         * safely till any native queries are used as part of this transaction either. See:
         * this.loanAccountDomainService.recalculateAccruals(loan);
         */
        try {
            loanRepaymentScheduleInstallmentRepository.saveAll(loan.getRepaymentScheduleInstallments());
            return this.loanRepositoryWrapper.saveAndFlush(loan);
        } catch (final JpaSystemException | DataIntegrityViolationException e) {
            final Throwable realCause = e.getCause();
            final List<ApiParameterError> dataValidationErrors = new ArrayList<>();
            final DataValidatorBuilder baseDataValidator = new DataValidatorBuilder(dataValidationErrors).resource("loan.transaction");
            if (realCause.getMessage().toLowerCase().contains("external_id_unique")) {
                baseDataValidator.reset().parameter(LoanApiConstants.externalIdParameterName).failWithCode("value.must.be.unique");
            }
            if (!dataValidationErrors.isEmpty()) {
                throw new PlatformApiDataValidationException("validation.msg.validation.errors.exist", "Validation errors exist.",
                        dataValidationErrors, e);
            }
            throw e;
        }
    }

    private void saveLoanWithDataIntegrityViolationChecks(final Loan loan) {
        try {
            this.loanRepositoryWrapper.save(loan);
        } catch (final JpaSystemException | DataIntegrityViolationException e) {
            final Throwable realCause = e.getCause();
            final List<ApiParameterError> dataValidationErrors = new ArrayList<>();
            final DataValidatorBuilder baseDataValidator = new DataValidatorBuilder(dataValidationErrors).resource("loan.transaction");
            if (realCause.getMessage().toLowerCase().contains("external_id_unique")) {
                baseDataValidator.reset().parameter(LoanApiConstants.externalIdParameterName).failWithCode("value.must.be.unique");
            }
            if (!dataValidationErrors.isEmpty()) {
                throw new PlatformApiDataValidationException("validation.msg.validation.errors.exist", "Validation errors exist.",
                        dataValidationErrors, e);
            }
        }
    }

    /****
     * TODO Vishwas: Pair with Ashok and re-factor collection sheet code-base
     *
     * May of the changes made to disburseLoan aren't being made here, should refactor to reuse disburseLoan ASAP
     *****/
    @Transactional
    @Override
    public Map<String, Object> bulkLoanDisbursal(final JsonCommand command, final CollectionSheetBulkDisbursalCommand bulkDisbursalCommand,
            Boolean isAccountTransfer) {
        final AppUser currentUser = getAppUserIfPresent();

        final SingleDisbursalCommand[] disbursalCommand = bulkDisbursalCommand.getDisburseTransactions();
        final Map<String, Object> changes = new LinkedHashMap<>();
        if (disbursalCommand == null) {
            return changes;
        }

        final LocalDate nextPossibleRepaymentDate = null;
        final LocalDate rescheduledRepaymentDate = null;

        for (final SingleDisbursalCommand singleLoanDisbursalCommand : disbursalCommand) {
            Loan loan = this.loanAssembler.assembleFrom(singleLoanDisbursalCommand.getLoanId());
            final LocalDate actualDisbursementDate = command.localDateValueOfParameterNamed("actualDisbursementDate");

            // validate ActualDisbursement Date Against Expected Disbursement
            // Date
            LoanProduct loanProduct = loan.loanProduct();
            if (loanProduct.isSyncExpectedWithDisbursementDate()) {
                syncExpectedDateWithActualDisbursementDate(loan, actualDisbursementDate);
            }
            checkClientOrGroupActive(loan);
            businessEventNotifierService.notifyPreBusinessEvent(new LoanDisbursalBusinessEvent(loan));

            final PaymentDetail paymentDetail = disbursalPaymentDetail(loan, command, changes, isAccountTransfer);

            // Bulk disbursement should happen on meeting date (mostly from
            // collection sheet).
            // FIXME: AA - this should be first meeting date based on
            // disbursement date and next available meeting dates
            // assuming repayment schedule won't regenerate because expected
            // disbursement and actual disbursement happens on same date
            loanDownPaymentTransactionValidator.validateAccountStatus(loan, LoanEvent.LOAN_DISBURSED);
            updateLoanCounters(loan, actualDisbursementDate);
            if (canDisburse(loan)) {
                Money amountBeforeAdjust = loan.getPrincipal();
                Money disburseAmount = loanDisbursementService.adjustDisburseAmount(loan, command, actualDisbursementDate);
                boolean recalculateSchedule = amountBeforeAdjust.isNotEqualTo(loan.getPrincipal());
                final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);
                if (isAccountTransfer) {
                    disburseLoanToSavings(loan, command, disburseAmount, paymentDetail);
                } else {
                    LoanTransaction disbursementTransaction = LoanTransaction.disbursement(loan, disburseAmount, paymentDetail,
                            actualDisbursementDate, txnExternalId, loan.getTotalOverpaidAsMoney());
                    disbursementTransaction.updateLoan(loan);
                    loan.addLoanTransaction(disbursementTransaction);
                    loanTransactionRepository.saveAndFlush(disbursementTransaction);
                    journalEntryPoster.postJournalEntriesForLoanTransaction(disbursementTransaction, false, false);
                    businessEventNotifierService
                            .notifyPostBusinessEvent(new LoanDisbursalTransactionBusinessEvent(disbursementTransaction));
                }
                LocalDate recalculateFrom = null;
                final ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom);
                final boolean scheduleRevisionRequired = regenerateScheduleOnDisbursement(command, loan, recalculateSchedule,
                        scheduleGeneratorDTO, nextPossibleRepaymentDate, rescheduledRepaymentDate);
                boolean downPaymentEnabled = loan.getLoanProductRelatedDetail().isEnableDownPayment();
                if (loan.isInterestBearingAndInterestRecalculationEnabled() || downPaymentEnabled) {
                    createAndSaveLoanScheduleArchive(loan, scheduleGeneratorDTO);
                }
                disburseLoan(command, configurationDomainService.isPaymentTypeApplicableForDisbursementCharge(), paymentDetail, loan,
                        currentUser, changes, scheduleGeneratorDTO,
                        !scheduleRevisionRequired && loan.isEarlyDisbursementBeforeExpected(actualDisbursementDate));

                loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);

                LocalDate firstInstallmentDueDate = loan.fetchRepaymentScheduleInstallment(1).getDueDate();
                if (loan.isInterestBearingAndInterestRecalculationEnabled()
                        && (DateUtils.isBeforeBusinessDate(firstInstallmentDueDate) || loan.isDisbursementMissed())) {
                    loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
                }
            }
            if (!changes.isEmpty()) {
                createNote(loan, command, changes);
                loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
            }
            final Set<LoanCharge> loanCharges = loan.getActiveCharges();
            final Map<Long, BigDecimal> disBuLoanCharges = new HashMap<>();
            for (final LoanCharge loanCharge : loanCharges) {
                if (loanCharge.isDueAtDisbursement() && loanCharge.getChargePaymentMode().isPaymentModeAccountTransfer()
                        && loanCharge.isChargePending()) {
                    disBuLoanCharges.put(loanCharge.getId(), loanCharge.amountOutstanding());
                }
            }
            final Locale locale = command.extractLocale();
            final DateTimeFormatter fmt = DateTimeFormatter.ofPattern(command.dateFormat()).withLocale(locale);
            for (final Map.Entry<Long, BigDecimal> entrySet : disBuLoanCharges.entrySet()) {
                final PortfolioAccountData savingAccountData = this.accountAssociationsReadPlatformService
                        .retriveLoanLinkedAssociation(loan.getId());
                final SavingsAccount fromSavingsAccount = null;
                final boolean isRegularTransaction = true;
                final boolean isExceptionForBalanceCheck = false;
                final AccountTransferDTO accountTransferDTO = new AccountTransferDTO(actualDisbursementDate, entrySet.getValue(),
                        PortfolioAccountType.SAVINGS, PortfolioAccountType.LOAN, savingAccountData.getId(), loan.getId(),
                        "Loan Charge Payment", locale, fmt, null, null, LoanTransactionType.REPAYMENT_AT_DISBURSEMENT.getValue(),
                        entrySet.getKey(), null, AccountTransferType.CHARGE_PAYMENT.getValue(), null, null, ExternalId.empty(), null, null,
                        fromSavingsAccount, isRegularTransaction, isExceptionForBalanceCheck);
                this.accountTransfersWritePlatformService.transferFunds(accountTransferDTO);
            }
            updateRecurringCalendarDatesForInterestRecalculation(loan);
            loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan,
                    loan.isInterestBearingAndInterestRecalculationEnabled(), true);
            loanAccountDomainService.setLoanDelinquencyTag(loan, DateUtils.getBusinessLocalDate());
            businessEventNotifierService.notifyPostBusinessEvent(new LoanDisbursalBusinessEvent(loan));
        }

        return changes;
    }

    @Transactional
    @Override
    public CommandProcessingResult undoGLIMLoanDisbursal(final Long loanId, final JsonCommand command) {
        final Long parentLoanId = loanId;
        GroupLoanIndividualMonitoringAccount parentLoan = glimRepository.findById(parentLoanId).orElseThrow();
        List<Loan> childLoans = this.loanRepository.findByGlimId(loanId);
        CommandProcessingResult result = null;
        int count = 0;
        for (Loan loan : childLoans) {
            result = undoLoanDisbursal(loan.getId(), command);
            if (result.getLoanId() != null) {
                count++;
                // if all the child loans are approved, mark the parent loan as
                // approved
                if (count == parentLoan.getChildAccountsCount()) {
                    parentLoan.setLoanStatus(LoanStatus.APPROVED.getValue());
                    glimRepository.save(parentLoan);
                }
            }
        }
        return result;
    }

    @Transactional
    @Override
    public CommandProcessingResult undoLoanDisbursal(final Long loanId, final JsonCommand command) {
        Loan successor = loanAssembler.assembleFrom(loanId);
        if (!successor.isTopup()) {
            try (var reversal = disbursalReversalService.prepare(successor, command, false)) {
                CommandProcessingResult result = performUndoLoanDisbursal(loanId, command);
                disbursalReversalService.finish(successor);
                return result;
            }
        }
        LocalDate date = command.localDateValueOfParameterNamed("transactionDate");
        if (date == null) {
            date = DateUtils.getBusinessLocalDate();
        }
        String reason = command.stringValueOfParameterNamed("note");
        if (date == null || reason == null || reason.isBlank() || reason.length() > 1000) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.refinancing.reversal.reason.required",
                    "Refinance reversal requires an effective date and reason");
        }
        LoanRefinancingOperation operation = refinancingOperationService.prepareUndo(successor, date);
        if (operation.isReversed()) {
            return new CommandProcessingResultBuilder().withLoanId(loanId).withEntityId(loanId).with(Map.of("alreadyReversed", true))
                    .build();
        }
        try (var reversal = disbursalReversalService.prepare(successor, command, false);
                var accounting = RefinancingJournalContext.reverse(loanId, refinancingOperationService.operationLoanIds(successor),
                        operation.getTransactionIds(), date);
                var undo = RefinancingUndoContext.open(loanId)) {
            refinancingOperationService.reversePredecessors(successor, operation, command, date);
            CommandProcessingResult result = performUndoLoanDisbursal(loanId, command);
            refinancingOperationService.finishUndo(operation, date);
            disbursalReversalService.finish(successor);
            return result;
        }
    }

    private CommandProcessingResult performUndoLoanDisbursal(final Long loanId, final JsonCommand command) {
        Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);
        if (loan.isChargedOff()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.is.charged.off",
                    "Undo Loan: " + loanId + " disbursement is not allowed. Loan Account is Charged-off", loanId);
        }
        businessEventNotifierService.notifyPreBusinessEvent(new LoanUndoDisbursalBusinessEvent(loan));
        removeLoanCycle(loan);

        final LocalDate recalculateFrom = null;
        loan.setActualDisbursementDate(null);
        ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom);

        // Remove post dated checks if added.
        loan.removePostDatedChecks();

        loanDownPaymentTransactionValidator.validateAccountStatus(loan, LoanEvent.LOAN_DISBURSAL_UNDO);
        loanTransactionValidator.validateActivityNotBeforeClientOrGroupTransferDate(loan, LoanEvent.LOAN_DISBURSAL_UNDO,
                loan.getDisbursementDate());
        final Map<String, Object> changes = undoDisbursal(loan, scheduleGeneratorDTO);

        loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);

        if (!changes.isEmpty()) {
            if (loan.isTopup() && loan.getClientId() != null && !RefinancingUndoContext.permits(loanId)) {
                final Long loanIdToClose = loan.getTopupLoanDetails().getLoanIdToClose();
                final LocalDate expectedDisbursementDate = command
                        .localDateValueOfParameterNamed(LoanApiConstants.expectedDisbursementDateParameterName);
                BigDecimal loanOutstanding = this.loanReadPlatformService
                        .retrieveLoanPrePaymentTemplate(LoanTransactionType.REPAYMENT, loanIdToClose, expectedDisbursementDate).getAmount();
                BigDecimal netDisbursalAmount = loan.getApprovedPrincipal().subtract(loanOutstanding);
                loan.adjustNetDisbursalAmount(netDisbursalAmount);
            }
            loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
            this.accountTransfersWritePlatformService.reverseAllTransactions(loanId, PortfolioAccountType.LOAN);
            createNote(loan, command, changes);
            businessEventNotifierService.notifyPostBusinessEvent(new LoanUndoDisbursalBusinessEvent(loan));
        }

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(loan.getId()) //
                .withEntityExternalId(loan.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes) //
                .build();
    }

    @Transactional
    @Override
    @SuppressFBWarnings("SLF4J_SIGN_ONLY_FORMAT")
    public CommandProcessingResult makeGLIMLoanRepayment(final Long loanId, final JsonCommand command) {

        final Long parentLoanId = loanId;

        glimRepository.findById(parentLoanId).orElseThrow();

        JsonArray repayments = command.arrayOfParameterNamed("formDataArray");
        JsonCommand childCommand;
        CommandProcessingResult result = null;
        JsonObject jsonObject;

        Long[] childLoanId = new Long[repayments.size()];
        for (int i = 0; i < repayments.size(); i++) {
            jsonObject = repayments.get(i).getAsJsonObject();
            log.debug("{}", jsonObject.toString());
            childLoanId[i] = jsonObject.get("loanId").getAsLong();
        }
        int j = 0;
        for (JsonElement element : repayments) {
            childCommand = JsonCommand.fromExistingCommand(command, element);
            result = makeLoanRepayment(LoanTransactionType.REPAYMENT, childLoanId[j++], childCommand, false);
        }
        return result;
    }

    @Transactional
    @Override
    public CommandProcessingResult makeLoanRepayment(final LoanTransactionType repaymentTransactionType, final Long loanId,
            final JsonCommand command, final boolean isRecoveryRepayment) {
        final String chargeRefundChargeType = null;
        return makeLoanRepaymentWithChargeRefundChargeType(repaymentTransactionType, loanId, command, isRecoveryRepayment,
                chargeRefundChargeType);
    }

    private void recalculateLoanWithInterestPaymentWaiverTxn(Loan loan, LoanTransaction newInterestPaymentWaiverTransaction) {
        LocalDate recalculateFrom = null;
        LocalDate transactionDate = newInterestPaymentWaiverTransaction.getTransactionDate();
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            recalculateFrom = transactionDate;
        }
        final ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom, null);

        newInterestPaymentWaiverTransaction.updateLoan(loan);

        final boolean isTransactionChronologicallyLatest = loanTransactionService.isChronologicallyLatestRepaymentOrWaiver(loan,
                newInterestPaymentWaiverTransaction);

        final LoanRepaymentScheduleInstallment currentInstallment = loan.fetchLoanRepaymentScheduleInstallmentByDueDate(transactionDate);

        boolean reprocess = true;
        if (!loan.isForeclosure() && isTransactionChronologicallyLatest && DateUtils.isEqualBusinessDate(transactionDate)
                && currentInstallment != null && currentInstallment.getTotalOutstanding(loan.getCurrency())
                        .isEqualTo(newInterestPaymentWaiverTransaction.getAmount(loan.getCurrency()))) {
            reprocess = false;
        }

        if (isTransactionChronologicallyLatest && (!reprocess || !loan.isInterestBearingAndInterestRecalculationEnabled())
                && !loan.isForeclosure()) {
            loanTransactionProcessingService.processLatestTransaction(loan.getTransactionProcessingStrategyCode(),
                    newInterestPaymentWaiverTransaction, new TransactionCtx(loan.getCurrency(), loan.getRepaymentScheduleInstallments(),
                            loan.getActiveCharges(), new MoneyHolder(loan.getTotalOverpaidAsMoney()), null));

            reprocess = false;
            if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
                if (currentInstallment == null || currentInstallment.isNotFullyPaidOff()) {
                    reprocess = true;
                } else {
                    final LoanRepaymentScheduleInstallment nextInstallment = loan
                            .fetchRepaymentScheduleInstallment(currentInstallment.getInstallmentNumber() + 1);
                    if (nextInstallment != null && nextInstallment.getTotalPaidInAdvance(loan.getCurrency()).isGreaterThanZero()) {
                        reprocess = true;
                    }
                }
            }
            if (!reprocess) {
                loan.addLoanTransaction(newInterestPaymentWaiverTransaction);
            }
        }
        if (reprocess) {
            reprocessChangedLoanTransactions(loan, newInterestPaymentWaiverTransaction, scheduleGeneratorDTO);
        }

        loanLifecycleStateMachine.determineAndTransition(loan, newInterestPaymentWaiverTransaction.getTransactionDate());
    }

    private void reprocessChangedLoanTransactions(Loan loan, LoanTransaction newInterestPaymentWaiverTransaction,
            ScheduleGeneratorDTO scheduleGeneratorDTO) {
        if (loan.isCumulativeSchedule() && loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanScheduleService.regenerateRepaymentScheduleWithInterestRecalculation(loan, scheduleGeneratorDTO);
        } else if (loan.isProgressiveSchedule()) {
            loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
        }
        loan.addLoanTransaction(newInterestPaymentWaiverTransaction);
        reprocessLoanTransactionsService.reprocessTransactions(loan);

        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
            loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
        }
    }

    @Transactional
    @Override
    public CommandProcessingResult makeInterestPaymentWaiver(final JsonCommand command) {
        loanTransactionValidator.validateLoanTransactionInterestPaymentWaiver(command);

        final Long loanId = command.getLoanId();
        Loan loan = this.loanAssembler.assembleFrom(loanId);

        businessEventNotifierService.notifyPreBusinessEvent(new LoanTransactionInterestPaymentWaiverPreBusinessEvent(loan));

        final String noteText = command.stringValueOfParameterNamed("note");
        final Map<String, Object> changes = new LinkedHashMap<>();

        LoanTransaction newInterestPaymentWaiverTransaction = loanTransactionAssembler.assembleTransactionAndCalculateChanges(loan, command,
                changes);

        recalculateLoanWithInterestPaymentWaiverTxn(loan, newInterestPaymentWaiverTransaction);

        loanTransactionValidator.validateLoanTransactionInterestPaymentWaiverAfterRecalculation(loan);

        loanAccountService.saveLoanTransactionWithDataIntegrityViolationChecks(newInterestPaymentWaiverTransaction);
        journalEntryPoster.postJournalEntriesForLoanTransaction(newInterestPaymentWaiverTransaction, false, false);

        loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);

        saveNote(noteText, loan, newInterestPaymentWaiverTransaction);

        loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan, loan.isInterestBearingAndInterestRecalculationEnabled(),
                true);
        loanAccountDomainService.setLoanDelinquencyTag(loan, newInterestPaymentWaiverTransaction.getTransactionDate());

        // disable all active standing orders linked to this loan if status changes to closed
        loanAccountDomainService.disableStandingInstructionsLinkedToClosedLoan(loan);

        loanAccountDomainService.updateAndSavePostDatedChecksForIndividualAccount(loan, newInterestPaymentWaiverTransaction);
        loanAccountDomainService.updateAndSaveLoanCollateralTransactionsForIndividualAccounts(loan, newInterestPaymentWaiverTransaction);

        // Finished Notification
        final LoanTransactionBusinessEvent transactionRepaymentEvent = new LoanTransactionInterestPaymentWaiverPostBusinessEvent(
                newInterestPaymentWaiverTransaction);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanBalanceChangedBusinessEvent(loan));
        businessEventNotifierService.notifyPostBusinessEvent(transactionRepaymentEvent);

        return new CommandProcessingResultBuilder().withCommandId(command.commandId()) //
                .withLoanId(loan.getId()) //
                .withEntityId(newInterestPaymentWaiverTransaction.getId()) //
                .withEntityExternalId(newInterestPaymentWaiverTransaction.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .with(changes) //
                .build();
    }

    private void saveNote(String noteText, Loan loan, LoanTransaction loanTransaction) {
        if (StringUtils.isNotBlank(noteText)) {
            final Note note = Note.loanTransactionNote(loan, loanTransaction, noteText);
            this.noteRepository.save(note);
        }
    }

    @Transactional
    @Override
    public CommandProcessingResult makeLoanRepaymentWithChargeRefundChargeType(final LoanTransactionType repaymentTransactionType,
            final Long loanId, final JsonCommand command, final boolean isRecoveryRepayment, final String chargeRefundChargeType) {
        try (var balloonTarget = org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonRepaymentContext
                .target(command.parameterExists("balloonId") ? command.longValueOfParameterNamed("balloonId") : null)) {
            return makeLoanRepaymentWithBalloonTarget(repaymentTransactionType, loanId, command, isRecoveryRepayment,
                    chargeRefundChargeType);
        }
    }

    private CommandProcessingResult makeLoanRepaymentWithBalloonTarget(final LoanTransactionType repaymentTransactionType,
            final Long loanId, final JsonCommand command, final boolean isRecoveryRepayment, final String chargeRefundChargeType) {

        this.loanUtilService.validateRepaymentTransactionType(repaymentTransactionType);
        this.loanTransactionValidator.validateNewRepaymentTransaction(command.json());

        final LocalDate transactionDate = command.localDateValueOfParameterNamed("transactionDate");
        final BigDecimal transactionAmount = command.bigDecimalValueOfParameterNamed("transactionAmount");
        final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionDate", command.stringValueOfParameterNamed("transactionDate"));
        changes.put("transactionAmount", command.stringValueOfParameterNamed("transactionAmount"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());
        changes.put("paymentTypeId", command.longValueOfParameterNamed("paymentTypeId"));

        final String noteText = command.stringValueOfParameterNamed("note");
        if (StringUtils.isNotBlank(noteText)) {
            changes.put("note", noteText);
        }
        if (!txnExternalId.isEmpty()) {
            changes.put(LoanApiConstants.externalIdParameterName, txnExternalId);
        }
        Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (command.parameterExists("balloonId") && command.parameterExists("balloonQuoteHash")
                && StringUtils.isNotBlank(command.stringValueOfParameterNamed("balloonQuoteHash"))) {
            final Long target = command.longValueOfParameterNamed("balloonId");
            final String expected = org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonPaymentQuote.fingerprint(loan, target,
                    transactionDate, transactionAmount);
            if (!DateUtils.getBusinessLocalDate().equals(transactionDate)
                    || !expected.equals(command.stringValueOfParameterNamed("balloonQuoteHash"))) {
                throw org.apache.fineract.portfolio.loanaccount.domain.balloon.BalloonComponents.rule("payment.stale.quote",
                        "Refresh the balloon payment preview before posting");
            }
        }

        final PaymentDetail paymentDetail = (repaymentTransactionType == LoanTransactionType.REPAYMENT
                || repaymentTransactionType == LoanTransactionType.RECOVERY_REPAYMENT
                || repaymentTransactionType == LoanTransactionType.PAYOUT_REFUND
                || repaymentTransactionType == LoanTransactionType.MERCHANT_ISSUED_REFUND)
                        ? this.paymentDetailWritePlatformService.createAndPersistPaymentDetailOrDefault(command, changes, "EXTERNAL")
                        : this.paymentDetailWritePlatformService.createAndPersistPaymentDetail(command, changes);
        final Boolean isHolidayValidationDone = false;
        final HolidayDetailDTO holidayDetailDto = null;
        boolean isAccountTransfer = false;

        final var cashierSelection = repaymentTransactionType == LoanTransactionType.REPAYMENT && !isRecoveryRepayment
                ? loanCashierMovements.prepare(loan, paymentDetail, command.longValueOfParameterNamed("cashierId"), transactionDate, false)
                : null;
        LoanTransaction loanTransaction = this.loanAccountDomainService.makeRepayment(repaymentTransactionType, loan, transactionDate,
                transactionAmount, paymentDetail, noteText, txnExternalId, isRecoveryRepayment, chargeRefundChargeType, isAccountTransfer,
                holidayDetailDto, isHolidayValidationDone);
        loanTransactionRepository.saveAndFlush(loanTransaction);
        if (repaymentTransactionType == LoanTransactionType.REPAYMENT && !isRecoveryRepayment)
            loanCashierMovements.capture(cashierSelection, loanTransaction, loanTransaction.getAmount());
        loanTransactionRepository.saveAndFlush(loanTransaction);
        loan = loanTransaction.getLoan();
        this.loanAccountDomainService.updateAndSaveLoanCollateralTransactionsForIndividualAccounts(loan, loanTransaction);

        return new CommandProcessingResultBuilder().withCommandId(command.commandId()) //
                .withLoanId(loan.getId()) //
                .withEntityId(loanTransaction.getId()) //
                .withEntityExternalId(loanTransaction.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .with(changes) //
                .build();
    }

    @Transactional
    @Override
    public CommandProcessingResult makeSourceExactLoanRepayment(final Long loanId, final JsonCommand command) {
        return makeSourceExactLoanTransaction(loanId, command, LoanTransactionType.REPAYMENT);
    }

    @Transactional
    @Override
    public CommandProcessingResult makeSourceExactComponentReallocation(final Long loanId, final JsonCommand command) {
        this.loanTransactionValidator.validateSourceExactComponentReallocation(command.json());
        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (!CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor.STRATEGY_CODE.equals(loan.transactionProcessingStrategy())
                || !loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.component.reallocation.not.supported",
                    "Source-exact component reallocation requires the Credesal strategy and periodic accrual accounting");
        }
        final LocalDate transactionDate = command.localDateValueOfParameterNamed(LoanApiConstants.transactionDateParamName);
        final SourceExactRepaymentAllocation allocation = sourceExactAllocationFrom(command);
        final ExternalId externalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);
        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put(LoanApiConstants.transactionDateParamName,
                command.stringValueOfParameterNamed(LoanApiConstants.transactionDateParamName));
        changes.put(LoanApiConstants.TRANSACTION_AMOUNT_PARAMNAME, BigDecimal.ZERO);
        changes.put(LoanApiConstants.sourceExactPrincipalPortionParameterName, allocation.principal());
        changes.put(LoanApiConstants.sourceExactInterestPortionParameterName, allocation.interest());
        changes.put(LoanApiConstants.sourceExactFeeChargesPortionParameterName, allocation.feeCharges());
        changes.put(LoanApiConstants.sourceExactPenaltyChargesPortionParameterName, allocation.penaltyCharges());
        changes.put(LoanApiConstants.sourceSystemParameterName,
                command.stringValueOfParameterNamed(LoanApiConstants.sourceSystemParameterName));
        changes.put(LoanApiConstants.sourceReversalMovementIdsParameterName,
                command.stringValueOfParameterNamed(LoanApiConstants.sourceReversalMovementIdsParameterName));
        changes.put(LoanApiConstants.sourceRepaymentMovementIdParameterName,
                command.stringValueOfParameterNamed(LoanApiConstants.sourceRepaymentMovementIdParameterName));
        changes.put(LoanApiConstants.externalIdParameterName, externalId);
        final String note = command.stringValueOfParameterNamed(LoanApiConstants.noteParameterName);
        changes.put(LoanApiConstants.noteParameterName, note);
        final PaymentDetail paymentDetail = this.paymentDetailWritePlatformService.createAndPersistPaymentDetail(command, changes);
        final LoanTransaction transaction = this.loanAccountDomainService.makeSourceExactComponentReallocation(loan, transactionDate,
                paymentDetail, note, externalId, allocation,
                command.stringValueOfParameterNamed(LoanApiConstants.sourceSystemParameterName),
                command.stringValueOfParameterNamed(LoanApiConstants.sourceReversalMovementIdsParameterName),
                command.stringValueOfParameterNamed(LoanApiConstants.sourceRepaymentMovementIdParameterName));
        this.loanAccountDomainService.updateAndSaveLoanCollateralTransactionsForIndividualAccounts(transaction.getLoan(), transaction);
        return new CommandProcessingResultBuilder().withCommandId(command.commandId()).withLoanId(loan.getId())
                .withEntityId(transaction.getId()).withEntityExternalId(transaction.getExternalId()).withOfficeId(loan.getOfficeId())
                .withClientId(loan.getClientId()).withGroupId(loan.getGroupId()).with(changes).build();
    }

    record SourceExactActiveScheduleRow(Integer installmentNumber, LocalDate fromDate, LocalDate dueDate, BigDecimal principal,
            BigDecimal interest) {
    }

    @Transactional
    @Override
    public CommandProcessingResult importSourceExactActiveSchedule(final Long loanId, final JsonCommand command) {
        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (!loan.isOpen() || !CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor.STRATEGY_CODE
                .equals(loan.transactionProcessingStrategy()) || !loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.active.schedule.not.supported",
                    "Source-exact active schedule import requires an active Credesal periodic-accrual loan");
        }
        final String sourceSystem = command.stringValueOfParameterNamed(LoanApiConstants.sourceExactScheduleSourceSystemParamName);
        final String sourceLoanExternalId = command
                .stringValueOfParameterNamed(LoanApiConstants.sourceExactScheduleLoanExternalIdParamName);
        if (!"ARISSTO".equals(sourceSystem) || loan.getExternalId().isEmpty()
                || !Objects.equals(loan.getExternalId().getValue(), sourceLoanExternalId)
                || !isSourceExactScheduleExternalId(sourceLoanExternalId)) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.active.schedule.identity.invalid",
                    "Source-exact active schedule import requires the matching Arissto loan identity");
        }
        final long activeDisbursements = loan.getLoanTransactions().stream().filter(LoanTransaction::isNotReversed)
                .filter(LoanTransaction::isDisbursement).count();
        final long laterFinancialTransactions = loan.getLoanTransactions().stream().filter(LoanTransaction::isNotReversed)
                .filter(transaction -> !transaction.isDisbursement()).count();
        if (activeDisbursements < 1 || laterFinancialTransactions != 0) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.active.schedule.servicing.started",
                    "Source-exact active schedule must be imported after disbursement and before servicing starts");
        }

        final String dateFormat = command.stringValueOfParameterNamed("dateFormat");
        final Locale locale = command.extractLocale();
        final JsonArray rows = command.arrayOfParameterNamed(LoanApiConstants.sourceExactScheduleInstallmentsParamName);
        final List<SourceExactActiveScheduleRow> sourceRows = new ArrayList<>();
        for (final JsonElement row : rows) {
            sourceRows.add(new SourceExactActiveScheduleRow(
                    this.fromApiJsonHelper.extractIntegerNamed(LoanApiConstants.sourceExactScheduleInstallmentNumberParamName, row, locale),
                    this.fromApiJsonHelper.extractLocalDateNamed(LoanApiConstants.sourceExactScheduleFromDateParamName, row, dateFormat,
                            locale),
                    this.fromApiJsonHelper.extractLocalDateNamed(LoanApiConstants.dueDateParamName, row, dateFormat, locale),
                    this.fromApiJsonHelper.extractBigDecimalNamed(LoanApiConstants.sourceExactSchedulePrincipalParamName, row, locale),
                    this.fromApiJsonHelper.extractBigDecimalNamed(LoanApiConstants.sourceExactScheduleInterestParamName, row, locale)));
        }
        final boolean allowTerminalInstallmentAggregation = Boolean.TRUE
                .equals(command.booleanObjectValueOfParameterNamed(LoanApiConstants.sourceExactScheduleAllowTerminalAggregationParamName));
        applySourceExactActiveSchedule(loan, sourceRows, allowTerminalInstallmentAggregation);
        this.loanRepaymentScheduleInstallmentRepository.saveAll(loan.getRepaymentScheduleInstallments());
        this.loanBalanceService.updateLoanSummaryDerivedFields(loan);
        this.loanRepositoryWrapper.saveAndFlush(loan);

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put(LoanApiConstants.sourceExactScheduleSourceSystemParamName, sourceSystem);
        changes.put(LoanApiConstants.sourceExactScheduleLoanExternalIdParamName, sourceLoanExternalId);
        changes.put(LoanApiConstants.sourceExactScheduleInstallmentsParamName, sourceRows.size());
        return new CommandProcessingResultBuilder().withCommandId(command.commandId()).withLoanId(loan.getId()).withEntityId(loan.getId())
                .withEntityExternalId(loan.getExternalId()).withOfficeId(loan.getOfficeId()).withClientId(loan.getClientId())
                .withGroupId(loan.getGroupId()).with(changes).build();
    }

    @Transactional
    @Override
    public CommandProcessingResult importSourceExactResyncSchedule(final Long loanId, final JsonCommand command) {
        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (!loan.isOpen() || !CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor.STRATEGY_CODE
                .equals(loan.transactionProcessingStrategy()) || !loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.resync.schedule.not.supported",
                    "Source-exact full re-sync schedule replacement requires an active Credesal periodic-accrual loan");
        }
        final String sourceSystem = command.stringValueOfParameterNamed(LoanApiConstants.sourceExactScheduleSourceSystemParamName);
        final String sourceLoanExternalId = command
                .stringValueOfParameterNamed(LoanApiConstants.sourceExactScheduleLoanExternalIdParamName);
        if (!"ARISSTO".equals(sourceSystem) || loan.getExternalId().isEmpty()
                || !Objects.equals(loan.getExternalId().getValue(), sourceLoanExternalId)
                || !isSourceExactScheduleExternalId(sourceLoanExternalId)) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.resync.schedule.identity.invalid",
                    "Source-exact full re-sync schedule replacement requires the matching Arissto loan identity");
        }

        final String dateFormat = command.stringValueOfParameterNamed("dateFormat");
        final Locale locale = command.extractLocale();
        final JsonArray rows = command.arrayOfParameterNamed(LoanApiConstants.sourceExactScheduleInstallmentsParamName);
        final List<SourceExactActiveScheduleRow> sourceRows = new ArrayList<>();
        for (final JsonElement row : rows) {
            sourceRows.add(new SourceExactActiveScheduleRow(
                    this.fromApiJsonHelper.extractIntegerNamed(LoanApiConstants.sourceExactScheduleInstallmentNumberParamName, row, locale),
                    this.fromApiJsonHelper.extractLocalDateNamed(LoanApiConstants.sourceExactScheduleFromDateParamName, row, dateFormat,
                            locale),
                    this.fromApiJsonHelper.extractLocalDateNamed(LoanApiConstants.dueDateParamName, row, dateFormat, locale),
                    this.fromApiJsonHelper.extractBigDecimalNamed(LoanApiConstants.sourceExactSchedulePrincipalParamName, row, locale),
                    this.fromApiJsonHelper.extractBigDecimalNamed(LoanApiConstants.sourceExactScheduleInterestParamName, row, locale)));
        }
        validateSourceExactReplacementRows(loan, sourceRows);
        final String expectedCurrentHash = command
                .stringValueOfParameterNamed(LoanApiConstants.sourceExactScheduleExpectedCurrentHashParamName);
        final String requestedReplacementHash = command
                .stringValueOfParameterNamed(LoanApiConstants.sourceExactScheduleReplacementHashParamName);
        final long expectedTransactionCount = command
                .longValueOfParameterNamed(LoanApiConstants.sourceExactScheduleExpectedTransactionCountParamName);
        final String replacementHash = sourceExactScheduleHash(sourceRows);
        if (!Objects.equals(requestedReplacementHash, replacementHash)) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.resync.schedule.replacement.hash.invalid",
                    "Full re-sync replacement schedule does not match the immutable plan hash");
        }

        final List<SourceExactActiveScheduleRow> currentRows = loan.getRepaymentScheduleInstallments().stream()
                .filter(installment -> !installment.isDownPayment() && !installment.isAdditional())
                .sorted(Comparator.comparing(LoanRepaymentScheduleInstallment::getInstallmentNumber))
                .map(installment -> new SourceExactActiveScheduleRow(installment.getInstallmentNumber(), installment.getFromDate(),
                        installment.getDueDate(), installment.getPrincipal(), installment.getInterestCharged()))
                .toList();
        final String currentHash = sourceExactScheduleHash(currentRows);
        boolean replaced = false;
        if (!currentHash.equals(replacementHash)) {
            if (!currentHash.equals(expectedCurrentHash)) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.resync.schedule.current.hash.changed",
                        "The target schedule changed after the full re-sync plan was created");
            }
            final long activeDisbursements = loan.getLoanTransactions().stream().filter(LoanTransaction::isNotReversed)
                    .filter(LoanTransaction::isDisbursement).count();
            final long nonDisbursementTransactions = loan.getLoanTransactions().stream().filter(LoanTransaction::isNotReversed)
                    .filter(transaction -> !transaction.isDisbursement()).count();
            if (activeDisbursements < 1 || nonDisbursementTransactions != expectedTransactionCount) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.resync.schedule.transactions.changed",
                        "Loan transactions changed after the full re-sync plan was created");
            }
            replaceSourceExactSchedule(loan, sourceRows);
            this.reprocessLoanTransactionsService.reprocessTransactions(loan);
            this.loanRepaymentScheduleInstallmentRepository.saveAll(loan.getRepaymentScheduleInstallments());
            this.loanBalanceService.updateLoanSummaryDerivedFields(loan);
            this.loanRepositoryWrapper.saveAndFlush(loan);
            replaced = true;
        }

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put(LoanApiConstants.sourceExactScheduleSourceSystemParamName, sourceSystem);
        changes.put(LoanApiConstants.sourceExactScheduleLoanExternalIdParamName, sourceLoanExternalId);
        changes.put("previousScheduleHash", currentHash);
        changes.put(LoanApiConstants.sourceExactScheduleReplacementHashParamName, replacementHash);
        changes.put(LoanApiConstants.sourceExactScheduleInstallmentsParamName, sourceRows.size());
        changes.put("replaced", replaced);
        return new CommandProcessingResultBuilder().withCommandId(command.commandId()).withLoanId(loan.getId()).withEntityId(loan.getId())
                .withEntityExternalId(loan.getExternalId()).withOfficeId(loan.getOfficeId()).withClientId(loan.getClientId())
                .withGroupId(loan.getGroupId()).with(changes).build();
    }

    @Transactional
    @Override
    public CommandProcessingResult materializeSourceExactAccruals(final Long loanId, final JsonCommand command) {
        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (!loan.getStatus().isActive() || loan.isNpa() || loan.isChargedOff() || loan.isContractTermination()
                || !CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor.STRATEGY_CODE
                        .equals(loan.transactionProcessingStrategy())
                || !loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.accrual.catchup.not.supported",
                    "Source-exact accrual catch-up requires an active Credesal periodic-accrual loan");
        }

        final String sourceSystem = command.stringValueOfParameterNamed(LoanApiConstants.sourceExactScheduleSourceSystemParamName);
        final String sourceLoanExternalId = command
                .stringValueOfParameterNamed(LoanApiConstants.sourceExactScheduleLoanExternalIdParamName);
        if (!"ARISSTO".equals(sourceSystem) || loan.getExternalId().isEmpty()
                || !Objects.equals(loan.getExternalId().getValue(), sourceLoanExternalId)
                || !isSourceExactScheduleExternalId(sourceLoanExternalId)) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.accrual.catchup.identity.invalid",
                    "Source-exact accrual catch-up requires the matching Arissto loan identity");
        }

        final LocalDate requestedCutoffDate = command.localDateValueOfParameterNamed("cutoffDate");
        this.accountingCutoffMigrationValidationService.requireExactActiveCutoff(requestedCutoffDate);

        final LocalDate catchupThrough = requestedCutoffDate.minusDays(1);
        if (loan.isAccrualSuppressedOn(catchupThrough)) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.accrual.catchup.frozen",
                    "Source-exact accrual catch-up must complete before the loan is frozen");
        }
        final LocalDate previousAccruedTill = loan.getAccruedTill();
        if (previousAccruedTill == null || previousAccruedTill.isBefore(catchupThrough)) {
            try {
                this.loanAccrualsProcessingService.addPeriodicAccruals(catchupThrough, loan);
            } catch (final MultiException exception) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.accrual.catchup.failed",
                        "Source-exact accrual catch-up failed: {0}", exception.getMessage());
            }
            if (loan.getAccruedTill() == null || loan.getAccruedTill().isBefore(catchupThrough)) {
                loan.setAccruedTill(catchupThrough);
            }
            this.loanRepositoryWrapper.saveAndFlush(loan);
        }

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put(LoanApiConstants.sourceExactScheduleSourceSystemParamName, sourceSystem);
        changes.put(LoanApiConstants.sourceExactScheduleLoanExternalIdParamName, sourceLoanExternalId);
        changes.put("cutoffDate", requestedCutoffDate);
        changes.put("accruedTill", loan.getAccruedTill());
        changes.put("alreadyCaughtUp", previousAccruedTill != null && !previousAccruedTill.isBefore(catchupThrough));
        return new CommandProcessingResultBuilder().withCommandId(command.commandId()).withLoanId(loan.getId()).withEntityId(loan.getId())
                .withEntityExternalId(loan.getExternalId()).withOfficeId(loan.getOfficeId()).withClientId(loan.getClientId())
                .withGroupId(loan.getGroupId()).with(changes).build();
    }

    static void applySourceExactActiveSchedule(final Loan loan, final List<SourceExactActiveScheduleRow> sourceRows,
            final boolean allowTerminalInstallmentAggregation) {
        List<LoanRepaymentScheduleInstallment> targetRows = loan.getRepaymentScheduleInstallments().stream()
                .filter(installment -> !installment.isDownPayment() && !installment.isAdditional())
                .sorted(Comparator.comparing(LoanRepaymentScheduleInstallment::getInstallmentNumber)).toList();
        if (allowTerminalInstallmentAggregation && targetRows.size() == sourceRows.size() + 1) {
            final LoanRepaymentScheduleInstallment terminalInstallment = targetRows.get(targetRows.size() - 1);
            loan.getRepaymentScheduleInstallments().remove(terminalInstallment);
            targetRows = loan.getRepaymentScheduleInstallments().stream()
                    .filter(installment -> !installment.isDownPayment() && !installment.isAdditional())
                    .sorted(Comparator.comparing(LoanRepaymentScheduleInstallment::getInstallmentNumber)).toList();
        }
        if (sourceRows.isEmpty() || sourceRows.size() != targetRows.size()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.active.schedule.cardinality.invalid",
                    "Source-exact active schedule must match the native installment cardinality");
        }
        BigDecimal principalTotal = BigDecimal.ZERO;
        LocalDate previousDueDate = null;
        for (int index = 0; index < sourceRows.size(); index++) {
            final SourceExactActiveScheduleRow source = sourceRows.get(index);
            final LoanRepaymentScheduleInstallment target = targetRows.get(index);
            final int expectedNumber = index + 1;
            if (!Objects.equals(source.installmentNumber(), expectedNumber) || source.fromDate() == null || source.dueDate() == null
                    || source.principal() == null || source.interest() == null || source.principal().signum() < 0
                    || source.interest().signum() < 0 || !source.fromDate().isBefore(source.dueDate())
                    || previousDueDate != null && !source.dueDate().isAfter(previousDueDate)
                    || previousDueDate != null && !source.fromDate().equals(previousDueDate)) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.active.schedule.row.invalid",
                        "Source-exact active schedule rows must be complete, nonnegative, contiguous, and strictly ordered");
            }
            if (hasFinancialProgress(target)) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.active.schedule.installment.serviced",
                        "Source-exact active schedule cannot replace a serviced or accrued installment");
            }
            principalTotal = principalTotal.add(source.principal());
            previousDueDate = source.dueDate();
        }
        if (principalTotal.compareTo(loan.getApprovedPrincipal()) != 0) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.active.schedule.principal.invalid",
                    "Source-exact active schedule principal must equal the approved principal");
        }
        for (int index = 0; index < sourceRows.size(); index++) {
            final SourceExactActiveScheduleRow source = sourceRows.get(index);
            final LoanRepaymentScheduleInstallment target = targetRows.get(index);
            target.updateFromDate(source.fromDate());
            target.updateDueDate(source.dueDate());
            target.updatePrincipal(source.principal());
            target.updateInterestCharged(source.interest());
            target.updateObligationMet(false);
            target.updateObligationMetOnDate(null);
        }
        loan.setExpectedMaturityDate(sourceRows.getLast().dueDate());
    }

    static String sourceExactScheduleHash(final List<SourceExactActiveScheduleRow> rows) {
        final String material = rows
                .stream().map(row -> row.installmentNumber() + "|" + row.fromDate() + "|" + row.dueDate() + "|"
                        + canonicalDecimal(row.principal()) + "|" + canonicalDecimal(row.interest()))
                .reduce((left, right) -> left + "\n" + right).orElse("");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    static void replaceSourceExactSchedule(final Loan loan, final List<SourceExactActiveScheduleRow> sourceRows) {
        validateSourceExactReplacementRows(loan, sourceRows);
        final List<LoanRepaymentScheduleInstallment> replacements = sourceRows.stream()
                .map(row -> new LoanRepaymentScheduleInstallment(loan, row.installmentNumber(), row.fromDate(), row.dueDate(),
                        row.principal(), row.interest(), BigDecimal.ZERO, BigDecimal.ZERO, null, null, null, null, false, false, false))
                .toList();
        loan.updateLoanScheduleOnForeclosure(replacements);
        loan.setExpectedMaturityDate(sourceRows.getLast().dueDate());
    }

    private static void validateSourceExactReplacementRows(final Loan loan, final List<SourceExactActiveScheduleRow> sourceRows) {
        if (sourceRows.isEmpty()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.resync.schedule.empty",
                    "Source-exact full re-sync schedule cannot be empty");
        }
        BigDecimal principalTotal = BigDecimal.ZERO;
        LocalDate previousDueDate = null;
        for (int index = 0; index < sourceRows.size(); index++) {
            final SourceExactActiveScheduleRow source = sourceRows.get(index);
            if (!Objects.equals(source.installmentNumber(), index + 1) || source.fromDate() == null || source.dueDate() == null
                    || source.principal() == null || source.interest() == null || source.principal().signum() < 0
                    || source.interest().signum() < 0 || !source.fromDate().isBefore(source.dueDate())
                    || previousDueDate != null && !source.dueDate().isAfter(previousDueDate)
                    || previousDueDate != null && !source.fromDate().equals(previousDueDate)) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.resync.schedule.row.invalid",
                        "Source-exact full re-sync schedule rows must be complete, nonnegative, contiguous, and strictly ordered");
            }
            principalTotal = principalTotal.add(source.principal());
            previousDueDate = source.dueDate();
        }
        if (principalTotal.compareTo(loan.getApprovedPrincipal()) != 0) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.resync.schedule.principal.invalid",
                    "Source-exact full re-sync schedule principal must equal the approved principal");
        }
    }

    private static String canonicalDecimal(final BigDecimal value) {
        final BigDecimal normalized = value == null || value.signum() == 0 ? BigDecimal.ZERO : value.stripTrailingZeros();
        return normalized.toPlainString();
    }

    static boolean isSourceExactScheduleExternalId(final String externalId) {
        return externalId != null
                && (externalId.matches("ARISSTO:CRD:[0-9]+") || externalId.matches("PROOF:[a-z0-9][a-z0-9-]{0,23}:ARISSTO:CRD:[0-9]+"));
    }

    private static boolean hasFinancialProgress(final LoanRepaymentScheduleInstallment installment) {
        return hasAmount(installment.getPrincipalCompleted()) || hasAmount(installment.getPrincipalWrittenOff())
                || hasAmount(installment.getInterestPaid()) || hasAmount(installment.getInterestWaived())
                || hasAmount(installment.getInterestWrittenOff()) || hasAmount(installment.getInterestAccrued())
                || hasAmount(installment.getFeeChargesPaid()) || hasAmount(installment.getFeeChargesWaived())
                || hasAmount(installment.getFeeChargesWrittenOff()) || hasAmount(installment.getFeeAccrued())
                || hasAmount(installment.getPenaltyChargesPaid()) || hasAmount(installment.getPenaltyChargesWaived())
                || hasAmount(installment.getPenaltyChargesWrittenOff()) || hasAmount(installment.getPenaltyAccrued());
    }

    private static boolean hasAmount(final BigDecimal amount) {
        return amount != null && amount.signum() != 0;
    }

    @Transactional
    @Override
    public CommandProcessingResult makeSourceExactLoanGoodwillCredit(final Long loanId, final JsonCommand command) {
        return makeSourceExactLoanTransaction(loanId, command, LoanTransactionType.GOODWILL_CREDIT);
    }

    private CommandProcessingResult makeSourceExactLoanTransaction(final Long loanId, final JsonCommand command,
            final LoanTransactionType transactionType) {
        this.loanTransactionValidator.validateSourceExactRepaymentTransaction(command.json());

        final LocalDate transactionDate = command.localDateValueOfParameterNamed(LoanApiConstants.transactionDateParamName);
        final BigDecimal transactionAmount = command.bigDecimalValueOfParameterNamed(LoanApiConstants.TRANSACTION_AMOUNT_PARAMNAME);
        final SourceExactRepaymentAllocation allocation = sourceExactAllocationFrom(command);
        final String feeChargeExternalId = command
                .stringValueOfParameterNamed(LoanApiConstants.sourceExactFeeChargeExternalIdParameterName);
        final boolean transientChargeAllocation = command
                .booleanPrimitiveValueOfParameterNamed(LoanApiConstants.sourceExactTransientChargeAllocationParameterName);
        final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);
        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (!CredesalAccruedInterestLoanRepaymentScheduleTransactionProcessor.STRATEGY_CODE.equals(loan.transactionProcessingStrategy())) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.repayment.strategy.not.supported",
                    "Source-exact repayment is only supported by the Credesal accrued-interest transaction strategy");
        }

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put(LoanApiConstants.transactionDateParamName,
                command.stringValueOfParameterNamed(LoanApiConstants.transactionDateParamName));
        changes.put(LoanApiConstants.TRANSACTION_AMOUNT_PARAMNAME,
                command.stringValueOfParameterNamed(LoanApiConstants.TRANSACTION_AMOUNT_PARAMNAME));
        changes.put(LoanApiConstants.sourceExactPrincipalPortionParameterName, allocation.principal());
        changes.put(LoanApiConstants.sourceExactInterestPortionParameterName, allocation.interest());
        changes.put(LoanApiConstants.sourceExactFeeChargesPortionParameterName, allocation.feeCharges());
        changes.put(LoanApiConstants.sourceExactPenaltyChargesPortionParameterName, allocation.penaltyCharges());
        if (StringUtils.isNotBlank(feeChargeExternalId)) {
            if (!hasAmount(allocation.feeCharges())) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.fee.charge.unexpected",
                        "A source-exact fee charge identity requires a positive fee allocation");
            }
            changes.put(LoanApiConstants.sourceExactFeeChargeExternalIdParameterName, feeChargeExternalId);
        }
        if (transientChargeAllocation) {
            changes.put(LoanApiConstants.sourceExactTransientChargeAllocationParameterName, true);
        }
        changes.put(LoanApiConstants.localeParameterName, command.locale());
        changes.put(LoanApiConstants.dateFormatParameterName, command.dateFormat());
        changes.put(LoanApiConstants.PAYMENT_TYPE_PARAMNAME, command.longValueOfParameterNamed(LoanApiConstants.PAYMENT_TYPE_PARAMNAME));
        changes.put(LoanApiConstants.externalIdParameterName, txnExternalId);

        final String noteText = command.stringValueOfParameterNamed(LoanApiConstants.noteParameterName);
        if (StringUtils.isNotBlank(noteText)) {
            changes.put(LoanApiConstants.noteParameterName, noteText);
        }
        final PaymentDetail paymentDetail = this.paymentDetailWritePlatformService.createAndPersistPaymentDetail(command, changes);
        final LoanTransaction loanTransaction = this.loanAccountDomainService.makeSourceExactTransaction(transactionType, loan,
                transactionDate, transactionAmount, paymentDetail, noteText, txnExternalId, allocation, null, false, false, false,
                feeChargeExternalId, transientChargeAllocation);
        if (command.parameterExists("cashierId")) {
            loanTransaction.setCashierId(command.longValueOfParameterNamed("cashierId"));
        }
        this.loanAccountDomainService.updateAndSaveLoanCollateralTransactionsForIndividualAccounts(loanTransaction.getLoan(),
                loanTransaction);

        return new CommandProcessingResultBuilder().withCommandId(command.commandId()).withLoanId(loan.getId())
                .withEntityId(loanTransaction.getId()).withEntityExternalId(loanTransaction.getExternalId())
                .withOfficeId(loan.getOfficeId()).withClientId(loan.getClientId()).withGroupId(loan.getGroupId()).with(changes).build();
    }

    @Transactional
    @Override
    public Map<String, Object> makeLoanBulkRepayment(final CollectionSheetBulkRepaymentCommand bulkRepaymentCommand) {

        final SingleRepaymentCommand[] repaymentCommand = bulkRepaymentCommand.getLoanTransactions();
        final Map<String, Object> changes = new LinkedHashMap<>();
        final boolean isRecoveryRepayment = false;

        if (repaymentCommand == null) {
            return changes;
        }
        List<Long> transactionIds = new ArrayList<>();
        boolean isAccountTransfer = false;
        HolidayDetailDTO holidayDetailDTO = null;
        boolean isHolidayValidationDone = false;
        final boolean allowTransactionsOnHoliday = this.configurationDomainService.allowTransactionsOnHolidayEnabled();
        for (final SingleRepaymentCommand singleLoanRepaymentCommand : repaymentCommand) {
            if (singleLoanRepaymentCommand != null) {
                Loan loan = this.loanAssembler.assembleFrom(singleLoanRepaymentCommand.getLoanId());
                final List<Holiday> holidays = this.holidayRepository.findByOfficeIdAndGreaterThanDate(loan.getOfficeId(),
                        singleLoanRepaymentCommand.getTransactionDate());
                final WorkingDays workingDays = this.workingDaysRepository.findOne();
                final boolean allowTransactionsOnNonWorkingDay = this.configurationDomainService.allowTransactionsOnNonWorkingDayEnabled();
                boolean isHolidayEnabled;
                isHolidayEnabled = this.configurationDomainService.isRescheduleRepaymentsOnHolidaysEnabled();
                holidayDetailDTO = new HolidayDetailDTO(isHolidayEnabled, holidays, workingDays, allowTransactionsOnHoliday,
                        allowTransactionsOnNonWorkingDay);
                loanTransactionValidator.validateRepaymentDateIsOnHoliday(singleLoanRepaymentCommand.getTransactionDate(),
                        holidayDetailDTO.isAllowTransactionsOnHoliday(), holidayDetailDTO.getHolidays());
                loanTransactionValidator.validateRepaymentDateIsOnNonWorkingDay(singleLoanRepaymentCommand.getTransactionDate(),
                        holidayDetailDTO.getWorkingDays(), holidayDetailDTO.isAllowTransactionsOnNonWorkingDay());
                isHolidayValidationDone = true;
                break;
            }

        }
        for (final SingleRepaymentCommand singleLoanRepaymentCommand : repaymentCommand) {
            if (singleLoanRepaymentCommand != null) {
                final Loan loan = this.loanAssembler.assembleFrom(singleLoanRepaymentCommand.getLoanId());
                final PaymentDetail paymentDetail = singleLoanRepaymentCommand.getPaymentDetail();
                ExternalId externalId = singleLoanRepaymentCommand.getExternalId();
                if (externalId.isEmpty() && configurationDomainService.isExternalIdAutoGenerationEnabled()) {
                    externalId = ExternalId.generate();
                }
                if (paymentDetail != null && paymentDetail.getId() == null) {
                    this.paymentDetailWritePlatformService.persistPaymentDetail(paymentDetail);
                }
                final String chargeRefundChargeType = null;
                LoanTransaction loanTransaction = this.loanAccountDomainService.makeRepayment(LoanTransactionType.REPAYMENT, loan,
                        bulkRepaymentCommand.getTransactionDate(), singleLoanRepaymentCommand.getTransactionAmount(), paymentDetail,
                        bulkRepaymentCommand.getNote(), externalId, isRecoveryRepayment, chargeRefundChargeType, isAccountTransfer,
                        holidayDetailDTO, isHolidayValidationDone);
                transactionIds.add(loanTransaction.getId());
            }
        }
        changes.put("loanTransactions", transactionIds);
        return changes;
    }

    @Transactional
    @Override
    public CommandProcessingResult adjustLoanTransaction(final Long loanId, final Long transactionId, final JsonCommand command) {
        return adjustLoanTransaction(loanId, transactionId, command, false);
    }

    @Transactional
    @Override
    public CommandProcessingResult reverseSourceExactLoanTransaction(final Long loanId, final Long transactionId,
            final JsonCommand command) {
        return adjustLoanTransaction(loanId, transactionId, command, true);
    }

    private CommandProcessingResult adjustLoanTransaction(final Long loanId, final Long transactionId, final JsonCommand command,
            final boolean sourceExactReversal) {

        refinancingOperationService.assertIndependentAdjustmentAllowed(transactionId);
        this.loanTransactionValidator.validateTransaction(command.json());
        LoanTransaction transactionToAdjust = this.loanTransactionRepository.findByIdAndLoanId(command.entityId(), command.getLoanId())
                .orElseThrow(() -> new LoanTransactionNotFoundException(command.entityId(), command.getLoanId()));

        Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (loan.getStatus().isClosed() && loan.getLoanSubStatus() != null && loan.getLoanSubStatus().equals(LoanSubStatus.FORECLOSED)) {
            final String defaultUserMessage = "The loan cannot reopened as it is foreclosed.";
            throw new LoanForeclosureException("loan.cannot.be.reopened.as.it.is.foreclosured", defaultUserMessage, loanId);
        }
        checkClientOrGroupActive(loan);

        businessEventNotifierService.notifyPreBusinessEvent(
                new LoanAdjustTransactionBusinessEvent(new LoanAdjustTransactionBusinessEvent.Data(transactionToAdjust)));
        if (this.accountTransfersReadPlatformService.isAccountTransfer(transactionId, PortfolioAccountType.LOAN)) {
            throw new PlatformServiceUnavailableException("error.msg.loan.transfer.transaction.update.not.allowed",
                    "Loan transaction: " + transactionId + " update not allowed as it involves in account transfer", transactionId);
        }
        if (loan.isClosedWrittenOff()) {
            throw new PlatformServiceUnavailableException("error.msg.loan.written.off.update.not.allowed",
                    "Loan transaction: " + transactionId + " update not allowed as loan status is written off", transactionId);
        }

        if (transactionToAdjust.hasChargebackLoanTransactionRelations()) {
            throw new PlatformServiceUnavailableException("error.msg.loan.transaction.update.not.allowed",
                    "Loan transaction: " + transactionId + " update not allowed as loan transaction is linked to other transactions",
                    transactionId);
        }

        if (transactionToAdjust.isInterestRefund()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.transaction.update.not.allowed",
                    "Interest refund transaction: " + transactionId + " cannot be reversed or adjusted directly", transactionId);
        }

        Long commandId = command.commandId();
        final String noteText = command.stringValueOfParameterNamed("note");
        final LocalDate transactionDate = command.localDateValueOfParameterNamed("transactionDate");
        final BigDecimal transactionAmount = command.bigDecimalValueOfParameterNamed("transactionAmount");
        final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

        final boolean isAdjustCommand = (transactionAmount.compareTo(BigDecimal.ZERO) > 0);
        if (sourceExactReversal && transactionAmount.signum() != 0) {
            throw new InvalidLoanTransactionTypeException("transaction", "source.exact.reversal.must.be.zero",
                    "A source-exact reversal must have zero transaction amount.");
        }
        if (isAdjustCommand && !transactionToAdjust.isEditable()) {
            final String errorMessage = "Loan transaction: " + transactionId + " update not allowed as loan transaction is a "
                    + transactionToAdjust.getTypeOf().getCode();
            throw new InvalidLoanTransactionTypeException("transaction", "error.msg.loan.transaction.update.not.allowed", errorMessage);
        }

        // We dont need auto generation for reversal external id... if it is not provided, it remains null (empty)
        final String reversalExternalId = command.stringValueOfParameterNamedAllowingNull(LoanApiConstants.REVERSAL_EXTERNAL_ID_PARAMNAME);
        final ExternalId reversalTxnExternalId = ExternalIdFactory.produce(reversalExternalId);

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionDate", command.stringValueOfParameterNamed("transactionDate"));
        changes.put("transactionAmount", command.stringValueOfParameterNamed("transactionAmount"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());
        changes.put("paymentTypeId", command.longValueOfParameterNamed("paymentTypeId"));

        final PaymentDetail requestedPaymentDetail = this.paymentDetailWritePlatformService.createPaymentDetail(command, changes);
        final PaymentDetail originalPaymentDetail = transactionToAdjust.getPaymentDetail();
        final PaymentDetail paymentDetail = requestedPaymentDetail != null
                ? PaymentDetail.generatePaymentDetail(requestedPaymentDetail.getPaymentType(), command, changes, originalPaymentDetail)
                : originalPaymentDetail == null ? null
                        : PaymentDetail.generatePaymentDetail(originalPaymentDetail.getPaymentType(), command, changes,
                                originalPaymentDetail);

        LoanAdjustmentParameter parameter = LoanAdjustmentParameter.builder().transactionAmount(transactionAmount)
                .paymentDetail(paymentDetail).transactionDate(transactionDate).txnExternalId(txnExternalId)
                .reversalTxnExternalId(reversalTxnExternalId).reversalEffectiveDate(sourceExactReversal ? transactionDate : null)
                .noteText(noteText).build();

        return loanAdjustmentService.adjustLoanTransaction(loan, transactionToAdjust, parameter, commandId, changes);
    }

    @Transactional
    @Override
    public CommandProcessingResult chargebackLoanTransaction(final Long loanId, final Long transactionId, final JsonCommand command) {
        this.loanTransactionValidator.validateChargebackTransaction(command.json());

        LoanTransaction loanTransaction = this.loanTransactionRepository.findByIdAndLoanId(command.entityId(), command.getLoanId())
                .orElseThrow(() -> new LoanTransactionNotFoundException(command.entityId(), command.getLoanId()));

        if (loanTransaction.isReversed()) {
            throw new PlatformServiceUnavailableException("error.msg.loan.chargeback.operation.not.allowed",
                    "Loan transaction:" + transactionId + " chargeback not allowed as loan transaction repayment is reversed",
                    transactionId);
        }

        if (!loanTransaction.isTypeAllowedForChargeback()) {
            throw new PlatformServiceUnavailableException(
                    "error.msg.loan.chargeback.operation.not.allowed", "Loan transaction:" + transactionId
                            + " chargeback not allowed for loan transaction type, its type is " + loanTransaction.getTypeOf().getCode(),
                    transactionId);
        }

        Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (this.accountTransfersReadPlatformService.isAccountTransfer(transactionId, PortfolioAccountType.LOAN)) {
            throw new PlatformServiceUnavailableException("error.msg.loan.transfer.transaction.update.not.allowed",
                    "Loan transaction:" + transactionId + " chargeback not allowed as it involves in account transfer", transactionId);
        }
        if (loan.isClosedWrittenOff()) {
            throw new PlatformServiceUnavailableException("error.msg.loan.chargeback.operation.not.allowed",
                    "Loan transaction:" + transactionId + " chargeback not allowed as loan status is written off", transactionId);
        }
        if (loan.isInterestBearingAndInterestRecalculationEnabled() && !loan.isProgressiveSchedule()) {
            throw new PlatformServiceUnavailableException("error.msg.loan.chargeback.operation.not.allowed",
                    "Loan transaction:" + transactionId + " chargeback not allowed as loan product is interest recalculation enabled",
                    transactionId);
        }
        checkClientOrGroupActive(loan);

        businessEventNotifierService.notifyPreBusinessEvent(new LoanChargebackTransactionBusinessEvent(loanTransaction));

        final LocalDate transactionDate = DateUtils.getBusinessLocalDate();
        final BigDecimal transactionAmount = command.bigDecimalValueOfParameterNamed(LoanApiConstants.TRANSACTION_AMOUNT_PARAMNAME);
        final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionAmount", command.stringValueOfParameterNamed(LoanApiConstants.TRANSACTION_AMOUNT_PARAMNAME));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());
        changes.put("paymentTypeId", command.longValueOfParameterNamed(LoanApiConstants.PAYMENT_TYPE_PARAMNAME));

        final Money transactionAmountAsMoney = Money.of(loan.getCurrency(), transactionAmount);
        PaymentDetail paymentDetail = this.paymentDetailWritePlatformService.createPaymentDetail(command, changes);
        if (paymentDetail != null) {
            paymentDetail = this.paymentDetailWritePlatformService.persistPaymentDetail(paymentDetail);
        }
        LoanTransaction newTransaction = LoanTransaction.chargeback(loan, transactionAmountAsMoney, paymentDetail, transactionDate,
                txnExternalId);

        validateLoanTransactionAmountChargeBack(loanTransaction, newTransaction);

        if (loan.isInterestBearing() && loan.isInterestRecalculationEnabled() && loan.isProgressiveSchedule()) {
            final ScheduleGeneratorDTO scheduleGeneratorDTO = loanUtilService.buildScheduleGeneratorDTO(loan, null);
            loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
        }

        // Store the Loan Transaction Relation
        LoanTransactionRelation loanTransactionRelation = LoanTransactionRelation.linkToTransaction(loanTransaction, newTransaction,
                LoanTransactionRelationTypeEnum.CHARGEBACK);
        this.loanTransactionRelationRepository.save(loanTransactionRelation);

        handleChargebackTransaction(loan, newTransaction);

        newTransaction = this.loanTransactionRepository.saveAndFlush(newTransaction);
        // Create journal entries immediately for this transaction
        journalEntryPoster.postJournalEntriesForLoanTransaction(newTransaction, false, false);

        loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);

        final String noteText = command.stringValueOfParameterNamed(LoanApiConstants.noteParamName);
        if (StringUtils.isNotBlank(noteText)) {
            changes.put("note", noteText);
            Note note = Note.loanTransactionNote(loan, newTransaction, noteText);
            this.noteRepository.save(note);
        }

        this.loanAccountDomainService.setLoanDelinquencyTag(loan, transactionDate);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanChargebackTransactionBusinessEvent(newTransaction));
        businessEventNotifierService.notifyPostBusinessEvent(new LoanBalanceChangedBusinessEvent(loan));

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(newTransaction.getId()) //
                .withEntityExternalId(newTransaction.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes).build();
    }

    private void validateLoanTransactionAmountChargeBack(LoanTransaction loanTransaction, LoanTransaction chargebackTransaction) {
        BigDecimal actualAmount = BigDecimal.ZERO;
        for (LoanTransactionRelation loanTransactionRelation : loanTransaction.getLoanTransactionRelations()) {
            if (loanTransactionRelation.getRelationType().equals(LoanTransactionRelationTypeEnum.CHARGEBACK)
                    && loanTransactionRelation.getToTransaction().isNotReversed()) {
                actualAmount = actualAmount.add(loanTransactionRelation.getToTransaction().getAmount());
            }
        }
        actualAmount = actualAmount.add(chargebackTransaction.getAmount());
        if (loanTransaction.getAmount() != null && actualAmount.compareTo(loanTransaction.getAmount()) > 0) {
            throw new PlatformServiceUnavailableException("error.msg.loan.chargeback.operation.not.allowed",
                    "Loan transaction:" + loanTransaction.getId() + " chargeback not allowed as loan transaction amount is not enough",
                    loanTransaction.getId());
        }
    }

    @Transactional
    @Override
    public CommandProcessingResult waiveInterestOnLoan(final Long loanId, final JsonCommand command) {

        this.loanTransactionValidator.validateTransaction(command.json());

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionDate", command.stringValueOfParameterNamed("transactionDate"));
        changes.put("transactionAmount", command.stringValueOfParameterNamed("transactionAmount"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());
        final LocalDate transactionDate = command.localDateValueOfParameterNamed("transactionDate");
        final BigDecimal transactionAmount = command.bigDecimalValueOfParameterNamed("transactionAmount");
        final ExternalId externalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

        Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);

        final Money transactionAmountAsMoney = Money.of(loan.getCurrency(), transactionAmount);
        Money unrecognizedIncome = transactionAmountAsMoney.zero();
        Money interestComponent = transactionAmountAsMoney;
        if (loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()) {
            Money receivableInterest = loanBalanceService.getReceivableInterest(loan, transactionDate);
            if (transactionAmountAsMoney.isGreaterThan(receivableInterest)) {
                interestComponent = receivableInterest;
                unrecognizedIncome = transactionAmountAsMoney.minus(receivableInterest);
            }
        }
        final LoanTransaction waiveInterestTransaction = LoanTransaction.waiver(loan.getOffice(), loan, transactionAmountAsMoney,
                transactionDate, interestComponent, unrecognizedIncome, externalId);
        businessEventNotifierService.notifyPreBusinessEvent(new LoanWaiveInterestBusinessEvent(waiveInterestTransaction));
        LocalDate recalculateFrom = null;
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            recalculateFrom = transactionDate;
        }

        ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom);
        loanDownPaymentTransactionValidator.validateAccountStatus(loan, LoanEvent.LOAN_REPAYMENT_OR_WAIVER);
        loanTransactionValidator.validateActivityNotBeforeLastTransactionDate(loan, waiveInterestTransaction.getTransactionDate(),
                LoanEvent.LOAN_REPAYMENT_OR_WAIVER);
        loanTransactionValidator.validateActivityNotBeforeClientOrGroupTransferDate(loan, LoanEvent.LOAN_REPAYMENT_OR_WAIVER,
                waiveInterestTransaction.getTransactionDate());
        waiveInterest(loan, waiveInterestTransaction, scheduleGeneratorDTO);

        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
            loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
        }

        this.loanTransactionRepository.saveAndFlush(waiveInterestTransaction);
        journalEntryPoster.postJournalEntriesForLoanTransaction(waiveInterestTransaction, false, false);
        loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);

        final String noteText = command.stringValueOfParameterNamed("note");
        if (StringUtils.isNotBlank(noteText)) {
            changes.put("note", noteText);
            final Note note = Note.loanTransactionNote(loan, waiveInterestTransaction, noteText);
            this.noteRepository.save(note);
        }

        loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan, loan.isInterestBearingAndInterestRecalculationEnabled(),
                true);
        loanAccountDomainService.setLoanDelinquencyTag(loan, DateUtils.getBusinessLocalDate());
        businessEventNotifierService.notifyPostBusinessEvent(new LoanBalanceChangedBusinessEvent(loan));
        businessEventNotifierService.notifyPostBusinessEvent(new LoanWaiveInterestBusinessEvent(waiveInterestTransaction));
        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(waiveInterestTransaction.getId()) //
                .withEntityExternalId(waiveInterestTransaction.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes).build();
    }

    @Transactional
    @Override
    public CommandProcessingResult writeOff(final Long loanId, final JsonCommand command) {
        final AppUser currentUser = getAppUserIfPresent();

        this.loanTransactionValidator.validateTransactionWithNoAmount(command.json());

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionDate", command.stringValueOfParameterNamed("transactionDate"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());
        LocalDate transactionDate = command.localDateValueOfParameterNamed("transactionDate");
        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (command.hasParameter("writeoffReasonId")) {
            Long writeoffReasonId = command.longValueOfParameterNamed("writeoffReasonId");
            CodeValue writeoffReason = this.codeValueRepository
                    .findOneByCodeNameAndIdWithNotFoundDetection(LoanApiConstants.WRITEOFFREASONS, writeoffReasonId);
            changes.put("writeoffReasonId", writeoffReasonId);
            loan.updateWriteOffReason(writeoffReason);
        }

        checkClientOrGroupActive(loan);
        if (loan.isChargedOff() && DateUtils.isBefore(transactionDate, loan.getChargedOffOnDate())) {
            throw new GeneralPlatformDomainRuleException("error.msg.transaction.date.cannot.be.earlier.than.charge.off.date", "Loan: "
                    + loanId
                    + " backdated transaction is not allowed. Transaction date cannot be earlier than the charge-off date of the loan",
                    loanId);
        }
        businessEventNotifierService.notifyPreBusinessEvent(new LoanWrittenOffPreBusinessEvent(loan));
        entityDatatableChecksWritePlatformService.runTheCheckForProduct(loanId, EntityTables.LOAN.getName(),
                StatusEnum.WRITE_OFF.getValue(), EntityTables.LOAN.getForeignKeyColumnNameOnDatatable(), loan.productId());

        removeLoanCycle(loan);
        updateLoanCounters(loan, loan.getDisbursementDate());

        LocalDate recalculateFrom = null;
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            recalculateFrom = command.localDateValueOfParameterNamed("transactionDate");
        }

        ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom);
        final LocalDate writtenOffOnLocalDate = command.localDateValueOfParameterNamed(TRANSACTION_DATE);
        loanDownPaymentTransactionValidator.validateAccountStatus(loan, LoanEvent.WRITE_OFF_OUTSTANDING);
        loanTransactionValidator.validateActivityNotBeforeClientOrGroupTransferDate(loan, LoanEvent.WRITE_OFF_OUTSTANDING,
                writtenOffOnLocalDate);

        CommandProcessingResultBuilder builder = new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes);

        final Optional<LoanTransaction> loanTransactionOptional = closeAsWrittenOff(loan, command, changes, currentUser,
                scheduleGeneratorDTO);

        if (loanTransactionOptional.isPresent()) {
            final LoanTransaction loanTransaction = loanTransactionOptional.get();
            loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
            if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
                loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
            }
            this.loanTransactionRepository.saveAndFlush(loanTransaction);
            journalEntryPoster.postJournalEntriesForLoanTransaction(loanTransaction, false, false);
            saveLoanWithDataIntegrityViolationChecks(loan);
            final String noteText = command.stringValueOfParameterNamed("note");
            if (StringUtils.isNotBlank(noteText)) {
                changes.put("note", noteText);
                final Note note = Note.loanTransactionNote(loan, loanTransaction, noteText);
                this.noteRepository.save(note);
            }
            loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan,
                    loan.isInterestBearingAndInterestRecalculationEnabled(), true);
            loanAccountDomainService.setLoanDelinquencyTag(loan, DateUtils.getBusinessLocalDate());
            businessEventNotifierService.notifyPostBusinessEvent(new LoanBalanceChangedBusinessEvent(loan));
            businessEventNotifierService.notifyPostBusinessEvent(new LoanWrittenOffPostBusinessEvent(loanTransaction));

            builder.withEntityId(loanTransaction.getId()).withEntityExternalId(loanTransaction.getExternalId());
        }

        return builder.build();
    }

    @Transactional
    @Override
    public CommandProcessingResult closeLoan(final Long loanId, final JsonCommand command) {
        this.loanTransactionValidator.validateTransactionWithNoAmount(command.json());

        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);
        LocalDate transactionDate = command.localDateValueOfParameterNamed("transactionDate");
        if (loan.isChargedOff() && DateUtils.isBefore(transactionDate, loan.getChargedOffOnDate())) {
            throw new GeneralPlatformDomainRuleException("error.msg.transaction.date.cannot.be.earlier.than.charge.off.date", "Loan: "
                    + loanId
                    + " backdated transaction is not allowed. Transaction date cannot be earlier than the charge-off date of the loan",
                    loanId);
        }

        businessEventNotifierService.notifyPreBusinessEvent(new LoanCloseBusinessEvent(loan));

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionDate", command.stringValueOfParameterNamed("transactionDate"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());

        updateLoanCounters(loan, loan.getDisbursementDate());

        LocalDate recalculateFrom = null;
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            recalculateFrom = command.localDateValueOfParameterNamed("transactionDate");
        }

        final ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom);
        final LocalDate closureDate = command.localDateValueOfParameterNamed(TRANSACTION_DATE);
        loanDownPaymentTransactionValidator.validateAccountStatus(loan, LoanEvent.LOAN_CLOSED);
        loanTransactionValidator.validateActivityNotBeforeClientOrGroupTransferDate(loan, LoanEvent.REPAID_IN_FULL, closureDate);
        final Optional<LoanTransaction> loanTransactionOptional = close(loan, command, changes, scheduleGeneratorDTO);

        loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
        }

        loanTransactionOptional.ifPresent(loanTransaction -> {
            this.loanTransactionRepository.saveAndFlush(loanTransaction);
            journalEntryPoster.postJournalEntriesForLoanTransaction(loanTransaction, false, false);
        });
        saveLoanWithDataIntegrityViolationChecks(loan);

        final String noteText = command.stringValueOfParameterNamed("note");
        if (StringUtils.isNotBlank(noteText)) {
            changes.put("note", noteText);
            final Note note = Note.loanNote(loan, noteText);
            this.noteRepository.save(note);
        }

        loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan, loan.isInterestBearingAndInterestRecalculationEnabled(),
                true);

        loanAccountDomainService.setLoanDelinquencyTag(loan, DateUtils.getBusinessLocalDate());

        businessEventNotifierService.notifyPostBusinessEvent(new LoanCloseBusinessEvent(loan));

        // Update loan transaction on repayment.
        this.loanAccountDomainService.updateAndSaveLoanCollateralTransactionsForIndividualAccounts(loan, null);

        // disable all active standing instructions linked to the loan
        this.loanAccountDomainService.disableStandingInstructionsLinkedToClosedLoan(loan);

        CommandProcessingResult result;
        if (loanTransactionOptional.isPresent()) {
            result = new CommandProcessingResultBuilder() //
                    .withCommandId(command.commandId()) //
                    .withEntityId(loanTransactionOptional.get().getId()) //
                    .withEntityExternalId(loanTransactionOptional.get().getExternalId()) //
                    .withOfficeId(loan.getOfficeId()) //
                    .withClientId(loan.getClientId()) //
                    .withGroupId(loan.getGroupId()) //
                    .withLoanId(loanId) //
                    .with(changes).build();
        } else {
            result = new CommandProcessingResultBuilder() //
                    .withCommandId(command.commandId()) //
                    .withEntityId(loanId) //
                    .withEntityExternalId(loan.getExternalId()) //
                    .withOfficeId(loan.getOfficeId()) //
                    .withClientId(loan.getClientId()) //
                    .withGroupId(loan.getGroupId()) //
                    .withLoanId(loanId) //
                    .with(changes).build();
        }

        return result;
    }

    @Transactional
    @Override
    public CommandProcessingResult closeAsRescheduled(final Long loanId, final JsonCommand command) {

        this.loanTransactionValidator.validateTransactionWithNoAmount(command.json());

        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);
        if (loan.isChargedOff()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.is.charged.off",
                    "Loan: " + loanId + " Close as rescheduled is not allowed. Loan Account is Charged-off", loanId);
        }
        removeLoanCycle(loan);
        businessEventNotifierService.notifyPreBusinessEvent(new LoanCloseAsRescheduleBusinessEvent(loan));

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionDate", command.stringValueOfParameterNamed("transactionDate"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());

        closeAsMarkedForReschedule(loan, command, changes);

        saveLoanWithDataIntegrityViolationChecks(loan);

        final String noteText = command.stringValueOfParameterNamed("note");
        if (StringUtils.isNotBlank(noteText)) {
            changes.put("note", noteText);
            final Note note = Note.loanNote(loan, noteText);
            this.noteRepository.save(note);
        }
        businessEventNotifierService.notifyPostBusinessEvent(new LoanCloseAsRescheduleBusinessEvent(loan));

        // disable all active standing instructions linked to the loan
        this.loanAccountDomainService.disableStandingInstructionsLinkedToClosedLoan(loan);

        // Update loan transaction on repayment.
        this.loanAccountDomainService.updateAndSaveLoanCollateralTransactionsForIndividualAccounts(loan, null);

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(loanId) //
                .withEntityExternalId(loan.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes) //
                .build();
    }

    private void disburseLoanToLoan(final Loan loan, final JsonCommand command, final LoanRefinancingSettlement settlement,
            final BigDecimal amount, final ExternalId repaymentExternalId, final ExternalId transferExternalId,
            final SourceExactRepaymentAllocation sourceExactAllocation, final String sourceExactFeeChargeExternalId) {
        final LocalDate transactionDate = command.localDateValueOfParameterNamed("actualDisbursementDate");

        final Locale locale = command.extractLocale();
        final DateTimeFormatter fmt = DateTimeFormatter.ofPattern(command.dateFormat()).withLocale(locale);
        final AccountTransferDTO accountTransferDTO = new AccountTransferDTO(transactionDate, amount, PortfolioAccountType.LOAN,
                PortfolioAccountType.LOAN, loan.getId(), settlement.getLoanIdToClose(), "Loan Refinancing", locale, fmt,
                LoanTransactionType.DISBURSEMENT.getValue(), LoanTransactionType.REPAYMENT.getValue(), transferExternalId, loan, null,
                repaymentExternalId, sourceExactAllocation, sourceExactFeeChargeExternalId);
        AccountTransferDetails accountTransferDetails = this.accountTransfersWritePlatformService.repayLoanWithTopup(accountTransferDTO);
        final Long repaymentTransactionId = accountTransferDetails.getAccountTransferTransactions().stream()
                .map(transaction -> transaction.getToLoanTransaction()).filter(Objects::nonNull).map(LoanTransaction::getId).findFirst()
                .orElse(null);
        settlement.recordSettlement(accountTransferDetails.getId(), repaymentTransactionId, amount, sourceExactAllocation);
        if (!loan.getTopupLoanDetails().isConsolidation()) {
            loan.getTopupLoanDetails().setAccountTransferDetails(accountTransferDetails.getId());
        }
    }

    private void validateHistoricalRefinancingTarget(final JsonCommand command, final List<Loan> predecessors,
            final LocalDate settlementDate, final Set<String> newlyInsertedPayoffs) {
        final List<Loan> currentPredecessors = predecessors.stream().map(predecessor -> loanAssembler.assembleFrom(predecessor.getId()))
                .toList();
        assertHistoricalRefinancingTarget(command.arrayOfParameterNamed("expectedLaterTransactions"), currentPredecessors, settlementDate,
                newlyInsertedPayoffs);
    }

    static void assertHistoricalRefinancingTarget(final JsonArray rows, final List<Loan> predecessors, final LocalDate settlementDate,
            final Set<String> newlyInsertedPayoffs) {
        if (rows == null) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.guard.missing",
                    "Historical refinancing requires a frozen list of later native transactions");
        }
        final Map<String, JsonObject> expected = new HashMap<>();
        for (final JsonElement element : rows) {
            if (!element.isJsonObject()) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.guard.invalid",
                        "A historical refinancing target transaction must be an object");
            }
            final JsonObject row = element.getAsJsonObject();
            if (!row.has("loanId") || !row.has("externalId") || !row.has("date") || !row.has("amount") || !row.has("principal")
                    || !row.has("interest") || !row.has("fee") || !row.has("penalty")) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.guard.invalid",
                        "A historical refinancing target transaction is incomplete");
            }
            final String key = row.get("loanId").getAsLong() + ":" + row.get("externalId").getAsString();
            if (expected.put(key, row) != null) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.guard.duplicate",
                        "A historical refinancing target transaction appeared twice");
            }
        }
        for (final Loan predecessor : predecessors) {
            final String externalId = predecessor.getExternalId().getValue();
            if (!isSourceExactScheduleExternalId(externalId) || (newlyInsertedPayoffs.isEmpty() && !predecessor.isOpen())) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.predecessor.invalid",
                        "Historical refinancing requires an open Arissto predecessor");
            }
            for (final LoanTransaction transaction : predecessor.getLoanTransactions()) {
                if (!predecessor.isUserTransaction(transaction) || transaction.getTransactionDate().isBefore(settlementDate)) {
                    continue;
                }
                final String transactionExternalId = transaction.getExternalId().getValue();
                if (newlyInsertedPayoffs.contains(transactionExternalId)) {
                    continue;
                }
                if (transactionExternalId == null || !(transactionExternalId.startsWith("ARISSTO:")
                        || transactionExternalId.matches("PROOF:[a-z0-9][a-z0-9-]{0,23}:ARISSTO:.*"))) {
                    throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.unowned.activity",
                            "Historical refinancing cannot revise a predecessor with unrelated later activity");
                }
                final JsonObject row = expected.remove(predecessor.getId() + ":" + transactionExternalId);
                if (row == null || !transaction.getTransactionDate().toString().equals(row.get("date").getAsString())
                        || !sameRepairAmount(transaction.getAmount(predecessor.getCurrency()).getAmount(), row, "amount")
                        || !sameRepairAmount(transaction.getPrincipalPortion(predecessor.getCurrency()).getAmount(), row, "principal")
                        || !sameRepairAmount(transaction.getInterestPortion(predecessor.getCurrency()).getAmount(), row, "interest")
                        || !sameRepairAmount(transaction.getFeeChargesPortion(predecessor.getCurrency()).getAmount(), row, "fee")
                        || !sameRepairAmount(transaction.getPenaltyChargesPortion(predecessor.getCurrency()).getAmount(), row, "penalty")) {
                    throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.target.changed",
                            "A historical refinancing target transaction changed after planning");
                }
            }
        }
        if (!expected.isEmpty()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.repair.target.changed",
                    "A historical refinancing target transaction disappeared after planning");
        }
    }

    private static boolean sameRepairAmount(final BigDecimal actual, final JsonObject expected, final String field) {
        return expected.has(field) && actual.compareTo(expected.get(field).getAsBigDecimal()) == 0;
    }

    private void initializeLegacySourceExactRefinancing(final Loan loan, final JsonCommand command, final boolean sourceExactTopup) {
        if (!sourceExactTopup || loan.isTopup()) {
            return;
        }
        final JsonArray rows = command.arrayOfParameterNamed(LoanApiConstants.refinancingSettlements);
        if (rows == null || rows.isEmpty()) {
            return;
        }
        final List<Long> predecessorIds = new ArrayList<>();
        boolean hasLegacyCrossClientEvidence = false;
        for (JsonElement rowElement : rows) {
            final JsonObject row = rowElement.getAsJsonObject();
            final String settlementType = optionalString(row, LoanApiConstants.refinancingSettlementType);
            if (!"PARTIAL_PAYDOWN".equals(settlementType)) {
                predecessorIds.add(row.get(LoanApiConstants.loanIdToClose).getAsLong());
            }
            hasLegacyCrossClientEvidence |= optionalBoolean(row, LoanApiConstants.legacyCrossClientSettlement);
        }
        final boolean historicalOff = !loan.getLoanProductRelatedDetail().isInterestRecalculationEnabled()
                && !loan.getExternalId().isEmpty() && isSourceExactScheduleExternalId(loan.getExternalId().getValue());
        if (hasLegacyCrossClientEvidence || historicalOff) {
            if (predecessorIds.isEmpty() || Set.copyOf(predecessorIds).size() != predecessorIds.size()) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.predecessors.invalid",
                        "Historical refinancing requires distinct full-close predecessors");
            }
            loan.setIsTopup(true);
            loan.setTopupLoanDetails(new LoanTopupDetails(loan, predecessorIds));
        }
    }

    private void validateLegacyCrossClientMarkers(final Loan successor, final List<Loan> predecessors,
            final Set<Long> legacyCrossClientPredecessorIds) {
        for (Loan predecessor : predecessors) {
            final boolean crossClient = !Objects.equals(predecessor.getClientId(), successor.getClientId());
            final boolean markedLegacy = legacyCrossClientPredecessorIds.contains(predecessor.getId());
            if (crossClient != markedLegacy) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.legacy.cross.client.marker.invalid",
                        "Legacy cross-client evidence must be supplied exactly for cross-client predecessor loan %s", predecessor.getId());
            }
        }
    }

    private Map<Long, SourceExactRefinancingSettlement> sourceExactRefinancingSettlementsFrom(final JsonCommand command, final Loan loan) {
        final Map<Long, SourceExactRefinancingSettlement> result = new LinkedHashMap<>();
        final JsonArray rows = command.arrayOfParameterNamed(LoanApiConstants.refinancingSettlements);
        if (rows == null || rows.isEmpty()) {
            final Long predecessorLoanId = loan.getTopupLoanDetails().getLoanIdToClose();
            result.put(predecessorLoanId,
                    new SourceExactRefinancingSettlement(predecessorLoanId, sourceExactAllocationFrom(command),
                            ExternalIdFactory.produce(
                                    command.stringValueOfParameterNamed(LoanApiConstants.sourceExactTopupRepaymentExternalIdParameterName)),
                            ExternalIdFactory.produce(
                                    command.stringValueOfParameterNamed(LoanApiConstants.sourceExactTopupTransferExternalIdParameterName)),
                            false, null, null, null, null, null, null, "FULL_CLOSE",
                            command.stringValueOfParameterNamed(LoanApiConstants.sourceExactFeeChargeExternalIdParameterName)));
            return result;
        }
        for (JsonElement rowElement : rows) {
            final JsonObject row = rowElement.getAsJsonObject();
            final Long predecessorLoanId = row.get(LoanApiConstants.loanIdToClose).getAsLong();
            final SourceExactRepaymentAllocation allocation = new SourceExactRepaymentAllocation(
                    row.get(LoanApiConstants.sourceExactPrincipalPortionParameterName).getAsBigDecimal(),
                    row.get(LoanApiConstants.sourceExactInterestPortionParameterName).getAsBigDecimal(),
                    row.get(LoanApiConstants.sourceExactFeeChargesPortionParameterName).getAsBigDecimal(),
                    row.get(LoanApiConstants.sourceExactPenaltyChargesPortionParameterName).getAsBigDecimal());
            final String settlementType = Optional.ofNullable(optionalString(row, LoanApiConstants.refinancingSettlementType))
                    .orElse("FULL_CLOSE");
            final SourceExactRefinancingSettlement previous = result.put(predecessorLoanId,
                    new SourceExactRefinancingSettlement(predecessorLoanId, allocation,
                            ExternalIdFactory.produce(row.get(LoanApiConstants.refinancingRepaymentExternalId).getAsString()),
                            ExternalIdFactory.produce(row.get(LoanApiConstants.refinancingTransferExternalId).getAsString()),
                            optionalBoolean(row, LoanApiConstants.legacyCrossClientSettlement),
                            optionalString(row, LoanApiConstants.refinancingAuthorizationBasis),
                            optionalString(row, LoanApiConstants.refinancingSourceSystem),
                            optionalString(row, LoanApiConstants.refinancingSourceLiquidationId),
                            optionalString(row, LoanApiConstants.refinancingSourcePayoffMovementId),
                            optionalString(row, LoanApiConstants.refinancingSourceOperatorId),
                            optionalDate(row, LoanApiConstants.refinancingSourcePayoffDate), settlementType,
                            optionalString(row, LoanApiConstants.sourceExactFeeChargeExternalIdParameterName)));
            if (previous != null) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.refinancing.predecessor.duplicate",
                        "Predecessor loan %s appears more than once", predecessorLoanId);
            }
        }
        final Set<Long> fullCloseIds = result.values().stream().filter(settlement -> "FULL_CLOSE".equals(settlement.settlementType()))
                .map(SourceExactRefinancingSettlement::predecessorLoanId).collect(java.util.stream.Collectors.toSet());
        if (!fullCloseIds.equals(Set.copyOf(loan.getTopupLoanDetails().getLoanIdsToClose()))) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.predecessors.must.match",
                    "Source-exact settlement predecessors must exactly match the refinancing application");
        }
        return result;
    }

    private record SourceExactRefinancingSettlement(Long predecessorLoanId, SourceExactRepaymentAllocation allocation,
            ExternalId repaymentExternalId, ExternalId transferExternalId, boolean legacyCrossClient, String authorizationBasis,
            String sourceSystem, String sourceLiquidationId, String sourcePayoffMovementId, String sourceOperatorId,
            LocalDate sourcePayoffDate, String settlementType, String feeChargeExternalId) {

        private SourceExactRefinancingSettlement {
            final boolean hasFee = allocation.feeCharges().signum() > 0;
            final boolean hasFeeIdentity = StringUtils.isNotBlank(feeChargeExternalId);
            if (hasFee != hasFeeIdentity) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.fee.charge.invalid",
                        "A source-exact refinancing fee requires exactly one historical charge identity");
            }
            if (legacyCrossClient && (!"LEGACY_SOURCE_LIQUIDATION".equals(authorizationBasis) || !"ARISSTO".equals(sourceSystem)
                    || StringUtils.isAnyBlank(sourceLiquidationId, sourcePayoffMovementId, sourceOperatorId) || sourcePayoffDate == null)) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.legacy.cross.client.evidence.invalid",
                        "Legacy cross-client settlement evidence is incomplete or uses an unsupported authorization basis");
            }
            if (!Set.of("FULL_CLOSE", "PARTIAL_PAYDOWN").contains(settlementType)) {
                throw new GeneralPlatformDomainRuleException("error.msg.loan.source.exact.refinancing.settlement.type.invalid",
                        "Settlement type must be FULL_CLOSE or PARTIAL_PAYDOWN");
            }
        }
    }

    private static boolean optionalBoolean(final JsonObject row, final String parameter) {
        return row.has(parameter) && !row.get(parameter).isJsonNull() && row.get(parameter).getAsBoolean();
    }

    private static String optionalString(final JsonObject row, final String parameter) {
        return row.has(parameter) && !row.get(parameter).isJsonNull() ? row.get(parameter).getAsString() : null;
    }

    private static LocalDate optionalDate(final JsonObject row, final String parameter) {
        final String value = optionalString(row, parameter);
        return value == null ? null : LocalDate.parse(value);
    }

    private SourceExactRepaymentAllocation sourceExactAllocationFrom(final JsonCommand command) {
        return new SourceExactRepaymentAllocation(
                command.bigDecimalValueOfParameterNamed(LoanApiConstants.sourceExactPrincipalPortionParameterName),
                command.bigDecimalValueOfParameterNamed(LoanApiConstants.sourceExactInterestPortionParameterName),
                command.bigDecimalValueOfParameterNamed(LoanApiConstants.sourceExactFeeChargesPortionParameterName),
                command.bigDecimalValueOfParameterNamed(LoanApiConstants.sourceExactPenaltyChargesPortionParameterName));
    }

    protected Long disburseLoanToSavings(final Loan loan, final JsonCommand command, final Money amount,
            final PaymentDetail paymentDetail) {
        final LocalDate transactionDate = command.localDateValueOfParameterNamed("actualDisbursementDate");
        final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

        final Locale locale = command.extractLocale();
        final DateTimeFormatter fmt = DateTimeFormatter.ofPattern(command.dateFormat()).withLocale(locale);
        final PortfolioAccountData portfolioAccountData = this.accountAssociationsReadPlatformService
                .retriveLoanLinkedAssociation(loan.getId());
        if (portfolioAccountData == null) {
            final String errorMessage = "Disburse Loan with id:" + loan.getId() + " requires linked savings account for payment";
            throw new LinkedAccountRequiredException("loan.disburse.to.savings", errorMessage, loan.getId());
        }
        final SavingsAccount fromSavingsAccount = null;
        final boolean isExceptionForBalanceCheck = false;
        final boolean isRegularTransaction = true;
        final AccountTransferDTO accountTransferDTO = new AccountTransferDTO(transactionDate, amount.getAmount(), PortfolioAccountType.LOAN,
                PortfolioAccountType.SAVINGS, loan.getId(), portfolioAccountData.getId(), "Loan Disbursement", locale, fmt, paymentDetail,
                LoanTransactionType.DISBURSEMENT.getValue(), null, null, null, AccountTransferType.ACCOUNT_TRANSFER.getValue(), null, null,
                txnExternalId, loan, null, fromSavingsAccount, isRegularTransaction, isExceptionForBalanceCheck);
        return this.accountTransfersWritePlatformService.transferFunds(accountTransferDTO);
    }

    @Transactional
    @Override
    public LoanTransaction initiateLoanTransfer(final Loan loan, final LocalDate transferDate) {
        return initiateLoanTransfer(loan, transferDate, null);
    }

    @Transactional
    @Override
    public LoanTransaction initiateLoanTransfer(final Loan loan, final LocalDate transferDate, final LoanTransferAmounts amounts) {
        checkClientOrGroupActive(loan);
        validateTransactionsForTransfer(loan, transferDate);

        businessEventNotifierService.notifyPreBusinessEvent(new LoanInitiateTransferBusinessEvent(loan));

        ExternalId externalId = externalIdFactory.create();
        final LoanTransaction newTransferTransaction = amounts == null
                ? LoanTransaction.initiateTransfer(loan.getOffice(), loan, transferDate, externalId)
                : LoanTransaction.initiateTransfer(loan.getOffice(), loan, transferDate, externalId, amounts);
        loan.addLoanTransaction(newTransferTransaction);
        loanLifecycleStateMachine.transition(LoanEvent.LOAN_INITIATE_TRANSFER, loan);

        this.loanTransactionRepository.saveAndFlush(newTransferTransaction);
        journalEntryPoster.postJournalEntriesForLoanTransaction(newTransferTransaction, false, false);
        saveLoanWithDataIntegrityViolationChecks(loan);

        businessEventNotifierService.notifyPostBusinessEvent(new LoanInitiateTransferBusinessEvent(loan));
        return newTransferTransaction;
    }

    @Transactional
    @Override
    public LoanTransaction acceptLoanTransfer(final Loan loan, final LocalDate transferDate, final Office acceptedInOffice,
            final Staff loanOfficer) {
        return acceptLoanTransfer(loan, transferDate, acceptedInOffice, loanOfficer, null);
    }

    @Transactional
    @Override
    public LoanTransaction acceptLoanTransfer(final Loan loan, final LocalDate transferDate, final Office acceptedInOffice,
            final Staff loanOfficer, final LoanTransferAmounts amounts) {
        businessEventNotifierService.notifyPreBusinessEvent(new LoanAcceptTransferBusinessEvent(loan));
        ExternalId externalId = externalIdFactory.create();
        final LoanTransaction newTransferAcceptanceTransaction = amounts == null
                ? LoanTransaction.approveTransfer(acceptedInOffice, loan, transferDate, externalId)
                : LoanTransaction.approveTransfer(acceptedInOffice, loan, transferDate, externalId, amounts);
        loan.addLoanTransaction(newTransferAcceptanceTransaction);
        loanLifecycleStateMachine.transition(LoanEvent.LOAN_ACCEPT_TRANSFER, loan);
        if (loanOfficer != null) {
            loanOfficerService.reassignLoanOfficer(loan, loanOfficer, transferDate);
        }

        this.loanTransactionRepository.saveAndFlush(newTransferAcceptanceTransaction);
        journalEntryPoster.postJournalEntriesForLoanTransaction(newTransferAcceptanceTransaction, false, false);
        saveLoanWithDataIntegrityViolationChecks(loan);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanAcceptTransferBusinessEvent(loan));

        return newTransferAcceptanceTransaction;
    }

    @Transactional
    @Override
    public LoanTransaction withdrawLoanTransfer(final Loan loan, final LocalDate transferDate) {
        businessEventNotifierService.notifyPreBusinessEvent(new LoanWithdrawTransferBusinessEvent(loan));

        ExternalId externalId = externalIdFactory.create();

        final LoanTransaction newTransferAcceptanceTransaction = LoanTransaction.withdrawTransfer(loan.getOffice(), loan, transferDate,
                externalId);
        loan.addLoanTransaction(newTransferAcceptanceTransaction);
        loanLifecycleStateMachine.transition(LoanEvent.LOAN_WITHDRAW_TRANSFER, loan);

        this.loanTransactionRepository.saveAndFlush(newTransferAcceptanceTransaction);
        journalEntryPoster.postJournalEntriesForLoanTransaction(newTransferAcceptanceTransaction, false, false);
        saveLoanWithDataIntegrityViolationChecks(loan);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanWithdrawTransferBusinessEvent(loan));

        return newTransferAcceptanceTransaction;
    }

    @Transactional
    @Override
    public void rejectLoanTransfer(final Loan loan) {
        businessEventNotifierService.notifyPreBusinessEvent(new LoanRejectTransferBusinessEvent(loan));
        loanLifecycleStateMachine.transition(LoanEvent.LOAN_REJECT_TRANSFER, loan);
        saveLoanWithDataIntegrityViolationChecks(loan);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanRejectTransferBusinessEvent(loan));
    }

    @Transactional
    @Override
    public CommandProcessingResult loanReassignment(final Long loanId, final JsonCommand command) {

        this.loanTransactionValidator.validateUpdateOfLoanOfficer(command.json());

        final Long fromLoanOfficerId = command.longValueOfParameterNamed("fromLoanOfficerId");
        final Long toLoanOfficerId = command.longValueOfParameterNamed("toLoanOfficerId");

        final Staff fromLoanOfficer = this.loanAssembler.findLoanOfficerByIdIfProvided(fromLoanOfficerId);
        final Staff toLoanOfficer = this.loanAssembler.findLoanOfficerByIdIfProvided(toLoanOfficerId);
        final LocalDate dateOfLoanOfficerAssignment = command.localDateValueOfParameterNamed("assignmentDate");

        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);
        businessEventNotifierService.notifyPreBusinessEvent(new LoanReassignOfficerBusinessEvent(loan));
        if (!loan.hasLoanOfficer(fromLoanOfficer)) {
            throw new LoanOfficerAssignmentException(loanId, fromLoanOfficerId);
        }

        loanOfficerService.reassignLoanOfficer(loan, toLoanOfficer, dateOfLoanOfficerAssignment);

        saveLoanWithDataIntegrityViolationChecks(loan);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanReassignOfficerBusinessEvent(loan));

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(loanId) //
                .withEntityExternalId(loan.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .build();
    }

    @Transactional
    @Override
    public CommandProcessingResult bulkLoanReassignment(final JsonCommand command) {

        this.loanTransactionValidator.validateForBulkLoanReassignment(command.json());

        final Long fromLoanOfficerId = command.longValueOfParameterNamed("fromLoanOfficerId");
        final Long toLoanOfficerId = command.longValueOfParameterNamed("toLoanOfficerId");
        final String[] loanIds = command.arrayValueOfParameterNamed("loans");

        final LocalDate dateOfLoanOfficerAssignment = command.localDateValueOfParameterNamed("assignmentDate");

        final Staff fromLoanOfficer = this.loanAssembler.findLoanOfficerByIdIfProvided(fromLoanOfficerId);
        final Staff toLoanOfficer = this.loanAssembler.findLoanOfficerByIdIfProvided(toLoanOfficerId);
        List<Long> lockedLoanIds = new ArrayList<>();

        for (final String loanIdString : loanIds) {
            final Long loanId = Long.valueOf(loanIdString);
            final Loan loan = this.loanAssembler.assembleFrom(loanId);
            if (loanAccountLockService.isLoanHardLocked(loanId)) {
                lockedLoanIds.add(loanId);
            } else {
                businessEventNotifierService.notifyPreBusinessEvent(new LoanReassignOfficerBusinessEvent(loan));
                checkClientOrGroupActive(loan);

                if (!loan.hasLoanOfficer(fromLoanOfficer)) {
                    throw new LoanOfficerAssignmentException(loanId, fromLoanOfficerId);
                }

                loanOfficerService.reassignLoanOfficer(loan, toLoanOfficer, dateOfLoanOfficerAssignment);
                saveLoanWithDataIntegrityViolationChecks(loan);
                businessEventNotifierService.notifyPostBusinessEvent(new LoanReassignOfficerBusinessEvent(loan));
            }
        }
        if (!lockedLoanIds.isEmpty()) {
            throw new AccountLockCannotBeOverruledException("There are hard-lcoked loan accounts: " + lockedLoanIds);
        }
        this.loanRepositoryWrapper.flush();

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .build();
    }

    @Transactional
    @Override
    public CommandProcessingResult removeLoanOfficer(final Long loanId, final JsonCommand command) {

        final LoanUpdateCommand loanUpdateCommand = this.loanUpdateCommandFromApiJsonDeserializer.commandFromApiJson(command.json());

        loanUpdateCommand.validate();

        final LocalDate dateOfLoanOfficerUnassigned = command.localDateValueOfParameterNamed("unassignedDate");

        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);

        if (loan.getLoanOfficer() == null) {
            throw new LoanOfficerUnassignmentException(loanId);
        }
        businessEventNotifierService.notifyPreBusinessEvent(new LoanRemoveOfficerBusinessEvent(loan));

        loanOfficerValidator.validateUnassignDate(loan, dateOfLoanOfficerUnassigned);
        loan.removeLoanOfficer(dateOfLoanOfficerUnassigned);

        saveLoanWithDataIntegrityViolationChecks(loan);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanRemoveOfficerBusinessEvent(loan));

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(loanId) //
                .withEntityExternalId(loan.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .build();
    }

    @Transactional
    @Override
    public void applyMeetingDateChanges(final Calendar calendar, final Collection<CalendarInstance> loanCalendarInstances) {

        final Boolean rescheduleBasedOnMeetingDates = null;
        final LocalDate presentMeetingDate = null;
        final LocalDate newMeetingDate = null;

        applyMeetingDateChanges(calendar, loanCalendarInstances, rescheduleBasedOnMeetingDates, presentMeetingDate, newMeetingDate);

    }

    @Transactional
    @Override
    public void applyMeetingDateChanges(final Calendar calendar, final Collection<CalendarInstance> loanCalendarInstances,
            final Boolean rescheduleBasedOnMeetingDates, final LocalDate presentMeetingDate, final LocalDate newMeetingDate) {

        final boolean isHolidayEnabled = this.configurationDomainService.isRescheduleRepaymentsOnHolidaysEnabled();
        final WorkingDays workingDays = this.workingDaysRepository.findOne();
        final List<Long> existingTransactionIds = new ArrayList<>();
        final List<Long> existingReversedTransactionIds = new ArrayList<>();
        final Collection<LoanStatus> loanStatuses = new ArrayList<>(
                Arrays.asList(LoanStatus.SUBMITTED_AND_PENDING_APPROVAL, LoanStatus.APPROVED, LoanStatus.ACTIVE));
        final Collection<AccountType> loanTypes = new ArrayList<>(Arrays.asList(AccountType.GROUP, AccountType.JLG));
        final Collection<Long> loanIds = new ArrayList<>(loanCalendarInstances.size());
        // loop through loanCalendarInstances to get loan ids
        for (final CalendarInstance calendarInstance : loanCalendarInstances) {
            loanIds.add(calendarInstance.getEntityId());
        }

        final List<Loan> loans = this.loanRepositoryWrapper.findByIdsAndLoanStatusAndLoanType(loanIds, loanStatuses, loanTypes);
        List<Holiday> holidays;
        final LocalDate recalculateFrom = null;
        // loop through each loan to reschedule the repayment dates
        for (final Loan loan : loans) {
            if (loan != null) {
                if (loan.getExpectedFirstRepaymentOnDate() != null && loan.getExpectedFirstRepaymentOnDate().equals(presentMeetingDate)) {
                    final String defaultUserMessage = "Meeting calendar date update is not supported since its a first repayment date";
                    throw new CalendarParameterUpdateNotSupportedException("meeting.for.first.repayment.date", defaultUserMessage,
                            loan.getExpectedFirstRepaymentOnDate(), presentMeetingDate);
                }

                if (loan.isChargedOff()) {
                    throw new GeneralPlatformDomainRuleException("error.msg.loan.is.charged.off",
                            "Loan: " + loan.getId() + " reschedule is not allowed. Loan Account is Charged-off", loan.getId());
                }

                Boolean isSkipRepaymentOnFirstMonth = false;
                int numberOfDays = 0;
                boolean isSkipRepaymentOnFirstMonthEnabled = configurationDomainService.isSkippingMeetingOnFirstDayOfMonthEnabled();
                if (isSkipRepaymentOnFirstMonthEnabled) {
                    isSkipRepaymentOnFirstMonth = this.loanUtilService.isLoanRepaymentsSyncWithMeeting(loan.group(), calendar);
                    if (isSkipRepaymentOnFirstMonth) {
                        numberOfDays = configurationDomainService.retreivePeriodInNumberOfDaysForSkipMeetingDate().intValue();
                    }
                }

                holidays = this.holidayRepository.findByOfficeIdAndGreaterThanDate(loan.getOfficeId(), loan.getDisbursementDate());
                if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
                    ScheduleGeneratorDTO scheduleGeneratorDTO = loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom);
                    loanScheduleService.recalculateScheduleFromLastTransaction(loan, scheduleGeneratorDTO, existingTransactionIds,
                            existingReversedTransactionIds);
                    createAndSaveLoanScheduleArchive(loan, scheduleGeneratorDTO);
                } else if (rescheduleBasedOnMeetingDates != null && rescheduleBasedOnMeetingDates) {
                    updateLoanRepaymentScheduleDates(loan, calendar.getRecurrence(), isHolidayEnabled, holidays, workingDays,
                            presentMeetingDate, newMeetingDate, isSkipRepaymentOnFirstMonth, numberOfDays);
                } else {
                    updateLoanRepaymentScheduleDates(loan, calendar.getStartDateLocalDate(), calendar.getRecurrence(), isHolidayEnabled,
                            holidays, workingDays, isSkipRepaymentOnFirstMonth, numberOfDays);
                }

                loanAccrualsProcessingService.reprocessExistingAccruals(loan, false);
                if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
                    loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, false);
                }
                saveLoanWithDataIntegrityViolationChecks(loan);
                businessEventNotifierService.notifyPostBusinessEvent(new LoanRescheduledDueCalendarChangeBusinessEvent(loan));
                loanAccrualTransactionBusinessEventService.raiseBusinessEventForAccrualTransactions(loan, existingTransactionIds);
            }
        }
    }

    private void removeLoanCycle(final Loan loan) {
        final List<Loan> loansToUpdate;
        if (loan.isGroupLoan()) {
            if (loan.loanProduct().isIncludeInBorrowerCycle()) {
                loansToUpdate = this.loanRepositoryWrapper.getGroupLoansToUpdateLoanCounter(loan.getCurrentLoanCounter(), loan.getGroupId(),
                        AccountType.GROUP);
            } else {
                loansToUpdate = this.loanRepositoryWrapper.getGroupLoansToUpdateLoanProductCounter(loan.getLoanProductLoanCounter(),
                        loan.getGroupId(), AccountType.GROUP);
            }

        } else {
            if (loan.loanProduct().isIncludeInBorrowerCycle()) {
                loansToUpdate = this.loanRepositoryWrapper.getClientOrJLGLoansToUpdateLoanCounter(loan.getCurrentLoanCounter(),
                        loan.getClientId());
            } else {
                loansToUpdate = this.loanRepositoryWrapper.getClientLoansToUpdateLoanProductCounter(loan.getLoanProductLoanCounter(),
                        loan.getClientId());
            }

        }
        if (loansToUpdate != null) {
            updateLoanCycleCounter(loansToUpdate, loan);
        }
        loan.updateClientLoanCounter(null);
        loan.updateLoanProductLoanCounter(null);

    }

    private void updateLoanCounters(final Loan loan, final LocalDate actualDisbursementDate) {

        if (loan.isGroupLoan()) {
            final List<Loan> loansToUpdateForLoanCounter = this.loanRepositoryWrapper.getGroupLoansDisbursedAfter(actualDisbursementDate,
                    loan.getGroupId(), AccountType.GROUP);
            final Integer newLoanCounter = getNewGroupLoanCounter(loan);
            final Integer newLoanProductCounter = getNewGroupLoanProductCounter(loan);
            updateLoanCounter(loan, loansToUpdateForLoanCounter, newLoanCounter, newLoanProductCounter);
        } else {
            final List<Loan> loansToUpdateForLoanCounter = this.loanRepositoryWrapper
                    .getClientOrJLGLoansDisbursedAfter(actualDisbursementDate, loan.getClientId());
            final Integer newLoanCounter = getNewClientOrJLGLoanCounter(loan);
            final Integer newLoanProductCounter = getNewClientOrJLGLoanProductCounter(loan);
            updateLoanCounter(loan, loansToUpdateForLoanCounter, newLoanCounter, newLoanProductCounter);
        }
    }

    private Integer getNewGroupLoanCounter(final Loan loan) {

        Integer maxClientLoanCounter = this.loanRepositoryWrapper.getMaxGroupLoanCounter(loan.getGroupId(), AccountType.GROUP);
        if (maxClientLoanCounter == null) {
            maxClientLoanCounter = 1;
        } else {
            maxClientLoanCounter = maxClientLoanCounter + 1;
        }
        return maxClientLoanCounter;
    }

    private Integer getNewGroupLoanProductCounter(final Loan loan) {

        Integer maxLoanProductLoanCounter = this.loanRepositoryWrapper.getMaxGroupLoanProductCounter(loan.loanProduct().getId(),
                loan.getGroupId(), AccountType.GROUP);
        if (maxLoanProductLoanCounter == null) {
            maxLoanProductLoanCounter = 1;
        } else {
            maxLoanProductLoanCounter = maxLoanProductLoanCounter + 1;
        }
        return maxLoanProductLoanCounter;
    }

    private void updateLoanCounter(final Loan loan, final List<Loan> loansToUpdateForLoanCounter, Integer newLoanCounter,
            Integer newLoanProductCounter) {

        final boolean includeInBorrowerCycle = loan.loanProduct().isIncludeInBorrowerCycle();
        for (final Loan loanToUpdate : loansToUpdateForLoanCounter) {
            // Update client loan counter if loan product includeInBorrowerCycle
            // is true
            if (loanToUpdate.loanProduct().isIncludeInBorrowerCycle()) {
                Integer currentLoanCounter = loanToUpdate.getCurrentLoanCounter() == null ? 1 : loanToUpdate.getCurrentLoanCounter();
                if (newLoanCounter > currentLoanCounter) {
                    newLoanCounter = currentLoanCounter;
                }
                loanToUpdate.updateClientLoanCounter(++currentLoanCounter);
            }

            if (Objects.equals(loan.loanProduct().getId(), loanToUpdate.loanProduct().getId())) {
                Integer loanProductLoanCounter = loanToUpdate.getLoanProductLoanCounter();
                if (newLoanProductCounter > loanProductLoanCounter) {
                    newLoanProductCounter = loanProductLoanCounter;
                }
                loanToUpdate.updateLoanProductLoanCounter(++loanProductLoanCounter);
            }
        }

        if (includeInBorrowerCycle) {
            loan.updateClientLoanCounter(newLoanCounter);
        } else {
            loan.updateClientLoanCounter(null);
        }
        loan.updateLoanProductLoanCounter(newLoanProductCounter);
        this.loanRepositoryWrapper.save(loansToUpdateForLoanCounter);
    }

    private Integer getNewClientOrJLGLoanCounter(final Loan loan) {

        Integer maxClientLoanCounter = this.loanRepositoryWrapper.getMaxClientOrJLGLoanCounter(loan.getClientId());
        if (maxClientLoanCounter == null) {
            maxClientLoanCounter = 1;
        } else {
            maxClientLoanCounter = maxClientLoanCounter + 1;
        }
        return maxClientLoanCounter;
    }

    private Integer getNewClientOrJLGLoanProductCounter(final Loan loan) {

        Integer maxLoanProductLoanCounter = this.loanRepositoryWrapper.getMaxClientOrJLGLoanProductCounter(loan.loanProduct().getId(),
                loan.getClientId());
        if (maxLoanProductLoanCounter == null) {
            maxLoanProductLoanCounter = 1;
        } else {
            maxLoanProductLoanCounter = maxLoanProductLoanCounter + 1;
        }
        return maxLoanProductLoanCounter;
    }

    private void updateLoanCycleCounter(final List<Loan> loansToUpdate, final Loan loan) {

        final Integer currentLoanCounter = loan.getCurrentLoanCounter();
        final Integer currentLoanProductCounter = loan.getLoanProductLoanCounter();

        for (final Loan loanToUpdate : loansToUpdate) {
            if (loan.loanProduct().isIncludeInBorrowerCycle()) {
                Integer runningLoanCounter = loanToUpdate.getCurrentLoanCounter();
                if (runningLoanCounter > currentLoanCounter) {
                    loanToUpdate.updateClientLoanCounter(--runningLoanCounter);
                }
            }
            if (Objects.equals(loan.loanProduct().getId(), loanToUpdate.loanProduct().getId())) {
                Integer runningLoanProductCounter = loanToUpdate.getLoanProductLoanCounter();
                if (runningLoanProductCounter > currentLoanProductCounter) {
                    loanToUpdate.updateLoanProductLoanCounter(--runningLoanProductCounter);
                }
            }
        }
        this.loanRepositoryWrapper.save(loansToUpdate);
    }

    private void checkClientOrGroupActive(final Loan loan) {
        final Client client = loan.client();
        if (client != null && client.isNotActive()) {
            throw new ClientNotActiveException(client.getId());
        }
        final Group group = loan.group();
        if (group != null && group.isNotActive()) {
            throw new GroupNotActiveException(group.getId());
        }
    }

    @Override
    public CommandProcessingResult undoWriteOff(Long loanId) {

        Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);
        if (!loan.isClosedWrittenOff()) {
            throw new PlatformServiceUnavailableException("error.msg.loan.status.not.written.off.update.not.allowed",
                    "Loan :" + loanId + " update not allowed as loan status is not written off", loanId);
        }
        LoanTransaction writeOffTransaction = loan.findWriteOffTransaction();
        if (writeOffTransaction == null) {
            throw new PlatformServiceUnavailableException("error.msg.loan.write.off.transaction.not.found",
                    "Loan :" + loanId + " write off transaction not found", loanId);
        }
        businessEventNotifierService.notifyPreBusinessEvent(new LoanUndoWrittenOffBusinessEvent(writeOffTransaction));

        loanDownPaymentTransactionValidator.validateAccountStatus(loan, LoanEvent.WRITE_OFF_OUTSTANDING_UNDO);
        undoWrittenOff(loan);
        loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
        }
        loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);

        loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan, loan.isInterestBearingAndInterestRecalculationEnabled(),
                true);

        this.loanAccountDomainService.setLoanDelinquencyTag(loan, DateUtils.getBusinessLocalDate());

        journalEntryPoster.postJournalEntriesForLoanTransaction(writeOffTransaction, false, false);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanBalanceChangedBusinessEvent(loan));
        businessEventNotifierService.notifyPostBusinessEvent(new LoanUndoWrittenOffBusinessEvent(writeOffTransaction));

        return new CommandProcessingResultBuilder() //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .withEntityId(writeOffTransaction.getId()) //
                .withEntityExternalId(writeOffTransaction.getExternalId()) //
                .build();
    }

    private void validateMultiDisbursementData(final JsonCommand command, LocalDate expectedDisbursementDate,
            boolean isDisallowExpectedDisbursements, Loan loan) {
        final String json = command.json();
        final JsonElement element = this.fromApiJsonHelper.parse(json);

        final List<ApiParameterError> dataValidationErrors = new ArrayList<>();
        final DataValidatorBuilder baseDataValidator = new DataValidatorBuilder(dataValidationErrors).resource("loan");
        final JsonArray disbursementDataArray = command.arrayOfParameterNamed(LoanApiConstants.disbursementDataParameterName);

        if (isDisallowExpectedDisbursements) {
            if (!disbursementDataArray.isEmpty()) {
                final String errorMessage = "For this loan product, disbursement details are not allowed";
                throw new MultiDisbursementDataNotAllowedException(LoanApiConstants.disbursementDataParameterName, errorMessage);
            }
        } else {
            if (disbursementDataArray == null || disbursementDataArray.isEmpty()) {
                final String errorMessage = "For this loan product, disbursement details must be provided";
                throw new MultiDisbursementDataRequiredException(LoanApiConstants.disbursementDataParameterName, errorMessage);
            }
        }

        final BigDecimal principal = this.fromApiJsonHelper.extractBigDecimalWithLocaleNamed("approvedLoanAmount", element);

        loanApplicationValidator.validateLoanMultiDisbursementDate(element, baseDataValidator, expectedDisbursementDate, principal, loan);
        if (!dataValidationErrors.isEmpty()) {
            throw new PlatformApiDataValidationException(dataValidationErrors);
        }
    }

    private void validateForAddAndDeleteTranche(final Loan loan) {

        BigDecimal totalDisbursedAmount = BigDecimal.ZERO;
        Collection<LoanDisbursementDetails> loanDisburseDetails = loan.getDisbursementDetails();
        for (LoanDisbursementDetails disbursementDetails : loanDisburseDetails) {
            if (disbursementDetails.actualDisbursementDate() != null) {
                totalDisbursedAmount = totalDisbursedAmount.add(disbursementDetails.principal());
            }
        }
        if (totalDisbursedAmount.compareTo(loan.getApprovedPrincipal()) == 0) {
            final String errorMessage = "loan.disbursement.cannot.be.a.edited";
            throw new LoanMultiDisbursementException(errorMessage);
        }
    }

    @Override
    @Transactional
    public CommandProcessingResult addAndDeleteLoanDisburseDetails(Long loanId, JsonCommand command) {

        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);
        if (loan.isChargedOff()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.is.charged.off",
                    "Update Loan: " + loanId + " disbursement details is not allowed. Loan Account is Charged-off", loanId);
        }
        final Map<String, Object> actualChanges = new LinkedHashMap<>();
        LocalDate expectedDisbursementDate = loan.getExpectedDisbursedOnLocalDate();
        if (!loan.loanProduct().isMultiDisburseLoan()) {
            final String errorMessage = "loan.product.does.not.support.multiple.disbursals";
            throw new LoanMultiDisbursementException(errorMessage);
        }
        if (loan.isSubmittedAndPendingApproval() || loan.isClosed() || loan.isClosedWrittenOff()
                || loan.getStatus().isClosedObligationsMet() || loan.getStatus().isOverpaid()) {
            final String errorMessage = "cannot.modify.tranches.if.loan.is.pendingapproval.closed.overpaid.writtenoff";
            throw new LoanMultiDisbursementException(errorMessage);
        }
        validateMultiDisbursementData(command, expectedDisbursementDate, loan.loanProduct().isDisallowExpectedDisbursements(), loan);

        this.validateForAddAndDeleteTranche(loan);

        loanDisbursementService.updateDisbursementDetails(loan, command, actualChanges);

        if (loan.loanProduct().isDisallowExpectedDisbursements()) {
            if (!loan.getDisbursementDetails().isEmpty()) {
                final String errorMessage = "For this loan product, disbursement details are not allowed";
                throw new MultiDisbursementDataNotAllowedException(LoanApiConstants.disbursementDataParameterName, errorMessage);
            }
        } else {
            if (loan.getDisbursementDetails().isEmpty()) {
                final String errorMessage = "For this loan product, disbursement details must be provided";
                throw new MultiDisbursementDataRequiredException(LoanApiConstants.disbursementDataParameterName, errorMessage);
            }
        }

        if (loan.getDisbursementDetails().size() > loan.loanProduct().maxTrancheCount()) {
            final String errorMessage = "Number of tranche shouldn't be greater than " + loan.loanProduct().maxTrancheCount();
            throw new ExceedingTrancheCountException(LoanApiConstants.disbursementDataParameterName, errorMessage,
                    loan.loanProduct().maxTrancheCount(), loan.getDisbursementDetails().size());
        }
        LoanDisbursementDetails updateDetails = null;
        CommandProcessingResult result = processLoanDisbursementDetail(loan, loanId, command, updateDetails);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanUpdateDisbursementDataBusinessEvent(loan));
        return result;

    }

    private CommandProcessingResult processLoanDisbursementDetail(Loan loan, Long loanId, JsonCommand command,
            LoanDisbursementDetails loanDisbursementDetails) {
        final Map<String, Object> changes = new LinkedHashMap<>();
        LocalDate recalculateFrom = null;
        ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom);

        if (command.entityId() != null) {
            loanDownPaymentTransactionValidator.validateAccountStatus(loan, LoanEvent.LOAN_EDIT_MULTI_DISBURSE_DATE);
            updateDisbursementDateAndAmountForTranche(loan, loanDisbursementDetails, command, changes, scheduleGeneratorDTO);
        } else {
            loan.getLoanProductRelatedDetail().setPrincipal(loan.getPrincipalAmountForRepaymentSchedule());
            if (loan.isCumulativeSchedule() && loan.isInterestBearingAndInterestRecalculationEnabled()) {
                loanScheduleService.regenerateRepaymentScheduleWithInterestRecalculation(loan, scheduleGeneratorDTO);
            } else if (loan.isProgressiveSchedule()) {
                loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
                reprocessLoanTransactionsService.reprocessTransactions(loan);
            }
        }

        loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
        }

        loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            createLoanScheduleArchive(loan, scheduleGeneratorDTO);
        }
        loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan, loan.isInterestBearingAndInterestRecalculationEnabled(),
                true);
        this.loanAccountDomainService.setLoanDelinquencyTag(loan, DateUtils.getBusinessLocalDate());

        return new CommandProcessingResultBuilder() //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes).build();
    }

    @Override
    @Transactional
    public CommandProcessingResult updateDisbursementDateAndAmountForTranche(final Long loanId, final Long disbursementId,
            final JsonCommand command) {

        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);
        if (loan.isChargedOff()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.is.charged.off",
                    "Update Loan: " + loanId + " disbursement details is not allowed. Loan Account is Charged-off", loanId);
        }
        LoanDisbursementDetails loanDisbursementDetails = loan.fetchLoanDisbursementsById(disbursementId);
        this.loanTransactionValidator.validateUpdateDisbursementDateAndAmount(command.json(), loanDisbursementDetails);

        CommandProcessingResult result = processLoanDisbursementDetail(loan, loanId, command, loanDisbursementDetails);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanUpdateDisbursementDataBusinessEvent(loan));
        return result;

    }

    @Transactional
    @Override
    @Retry(name = "recalculateInterest", fallbackMethod = "fallbackRecalculateInterest")
    public void recalculateInterest(final long loanId) {
        Loan loan = this.loanAssembler.assembleFrom(loanId);
        recalculateInterest(loan);
    }

    @Transactional
    @Override
    public Loan recalculateInterest(Loan loan) {
        businessEventNotifierService.notifyPreBusinessEvent(new LoanInterestRecalculationBusinessEvent(loan));
        final List<Long> existingTransactionIds = new ArrayList<>();
        final List<Long> existingReversedTransactionIds = new ArrayList<>();

        if (loan.isCumulativeSchedule()) {
            LocalDate recalculateFrom = loan.fetchInterestRecalculateFromDate();
            ScheduleGeneratorDTO generatorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom);
            loanScheduleService.recalculateScheduleFromLastTransaction(loan, generatorDTO, existingTransactionIds,
                    existingReversedTransactionIds);
            loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
            if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
                loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
            }

            loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
            loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan,
                    loan.isInterestBearingAndInterestRecalculationEnabled(), true);
            businessEventNotifierService.notifyPostBusinessEvent(new LoanInterestRecalculationBusinessEvent(loan));
        } else {
            loanScheduleService.recalculateScheduleFromLastTransaction(loan, null, existingTransactionIds, existingReversedTransactionIds,
                    true);
            loanBalanceService.updateLoanSummaryDerivedFields(loan);
            loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
            businessEventNotifierService.notifyPostBusinessEvent(new LoanInterestRecalculationBusinessEvent(loan));
        }
        return loan;
    }

    @Override
    public CommandProcessingResult recoverFromGuarantor(final Long loanId) {
        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        this.guarantorDomainService.transferFundsFromGuarantor(loan);
        return new CommandProcessingResultBuilder().withLoanId(loanId).withEntityId(loanId).withEntityExternalId(loan.getExternalId())
                .build();
    }

    @SuppressWarnings("unused")
    public void fallbackRecalculateInterest(Throwable t) {
        // NOTE: allow caller to catch the exceptions
        // NOTE: wrap throwable only if really necessary
        throw errorHandler.getMappable(t, null, null, "loan.recalculateinterest");
    }

    @Override
    public void updateOriginalSchedule(Loan loan) {
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            final LocalDate recalculateFrom = null;
            ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom);
            createLoanScheduleArchive(loan, scheduleGeneratorDTO);
        }
    }

    private void createLoanScheduleArchive(final Loan loan, final ScheduleGeneratorDTO scheduleGeneratorDTO) {
        createAndSaveLoanScheduleArchive(loan, scheduleGeneratorDTO);

    }

    boolean regenerateScheduleOnDisbursement(final JsonCommand command, final Loan loan, final boolean recalculateSchedule,
            final ScheduleGeneratorDTO scheduleGeneratorDTO, final LocalDate nextPossibleRepaymentDate,
            final LocalDate rescheduledRepaymentDate) {
        final LocalDate actualDisbursementDate = command.localDateValueOfParameterNamed("actualDisbursementDate");
        BigDecimal emiAmount = command.bigDecimalValueOfParameterNamed(LoanApiConstants.fixedEmiAmountParameterName);

        boolean isEmiAmountChanged = false;
        LoanProduct loanProduct = loan.getLoanProduct();
        if ((loanProduct.isMultiDisburseLoan() || loanProduct.isCanDefineInstallmentAmount()) && emiAmount != null
                && emiAmount.compareTo(loan.retriveLastEmiAmount()) != 0) {
            if (loanProduct.isMultiDisburseLoan()) {
                final LocalDate dateValue = null;
                final boolean isSpecificToInstallment = false;
                final Boolean isChangeEmiIfRepaymentDateSameAsDisbursementDateEnabled = scheduleGeneratorDTO
                        .isChangeEmiIfRepaymentDateSameAsDisbursementDateEnabled();
                LocalDate effectiveDateFrom = actualDisbursementDate;
                if (!isChangeEmiIfRepaymentDateSameAsDisbursementDateEnabled && actualDisbursementDate.equals(nextPossibleRepaymentDate)) {
                    effectiveDateFrom = nextPossibleRepaymentDate.plusDays(1);
                }
                LoanTermVariations loanVariationTerms = new LoanTermVariations(LoanTermVariationType.EMI_AMOUNT.getValue(),
                        effectiveDateFrom, emiAmount, dateValue, isSpecificToInstallment, loan, LoanStatus.ACTIVE.getValue());
                loan.getLoanTermVariations().add(loanVariationTerms);
            } else {
                loan.setFixedEmiAmount(emiAmount);
            }
            isEmiAmountChanged = true;
        }
        if (rescheduledRepaymentDate != null && loanProduct.isMultiDisburseLoan()) {
            final boolean isSpecificToInstallment = false;
            LoanTermVariations loanVariationTerms = new LoanTermVariations(LoanTermVariationType.DUE_DATE.getValue(),
                    nextPossibleRepaymentDate, emiAmount, rescheduledRepaymentDate, isSpecificToInstallment, loan,
                    LoanStatus.ACTIVE.getValue());
            loan.getLoanTermVariations().add(loanVariationTerms);
        }

        final boolean dateRequiresRegeneration = !loan.isEarlyDisbursementBeforeExpected(actualDisbursementDate)
                && loan.isActualDisbursedOnDateEarlierOrLaterThanExpected(actualDisbursementDate);
        final boolean scheduleRevisionRequired = dateRequiresRegeneration || recalculateSchedule || isEmiAmountChanged
                || rescheduledRepaymentDate != null;
        if (scheduleRevisionRequired) {
            if (loan.isCumulativeSchedule() && loan.isInterestBearingAndInterestRecalculationEnabled()) {
                loanScheduleService.regenerateRepaymentScheduleWithInterestRecalculation(loan, scheduleGeneratorDTO);
            } else if (loan.isProgressiveSchedule()) {
                loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
            }
        }
        loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);

        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
        }
        return scheduleRevisionRequired;
    }

    private List<LoanRepaymentScheduleInstallment> retrieveRepaymentScheduleFromModel(LoanScheduleModel model) {
        final List<LoanRepaymentScheduleInstallment> installments = new ArrayList<>();
        for (final LoanScheduleModelPeriod scheduledLoanInstallment : model.getPeriods()) {
            if (scheduledLoanInstallment.isRepaymentPeriod() || scheduledLoanInstallment.isDownPaymentPeriod()) {
                final LoanRepaymentScheduleInstallment installment = new LoanRepaymentScheduleInstallment(null,
                        scheduledLoanInstallment.periodNumber(), scheduledLoanInstallment.periodFromDate(),
                        scheduledLoanInstallment.periodDueDate(), scheduledLoanInstallment.principalDue(),
                        scheduledLoanInstallment.interestDue(), scheduledLoanInstallment.feeChargesDue(),
                        scheduledLoanInstallment.penaltyChargesDue(), scheduledLoanInstallment.isRecalculatedInterestComponent(),
                        scheduledLoanInstallment.getLoanCompoundingDetails());
                installments.add(installment);
            }
        }
        return installments;
    }

    @Override
    public CommandProcessingResult creditBalanceRefund(Long loanId, JsonCommand command) {
        this.loanTransactionValidator.validateNewRefundTransaction(command.json());

        Loan loan = this.loanAssembler.assembleFrom(loanId);
        final LocalDate transactionDate = command.localDateValueOfParameterNamed("transactionDate");
        final BigDecimal transactionAmount = command.bigDecimalValueOfParameterNamed("transactionAmount");
        final String noteText = command.stringValueOfParameterNamedAllowingNull("note");
        final ExternalId externalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionDate", command.stringValueOfParameterNamed("transactionDate"));
        changes.put("transactionAmount", command.stringValueOfParameterNamed("transactionAmount"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());

        if (StringUtils.isNotBlank(noteText)) {
            changes.put("note", noteText);
        }
        if (!externalId.isEmpty()) {
            changes.put(LoanApiConstants.externalIdParameterName, externalId);
        }
        changes.put("paymentTypeId", command.longValueOfParameterNamed(LoanApiConstants.PAYMENT_TYPE_PARAMNAME));

        PaymentDetail paymentDetail = this.paymentDetailWritePlatformService.createAndPersistPaymentDetailOrDefault(command, changes,
                "EXTERNAL");
        if (paymentDetail != null) {
            paymentDetail = this.paymentDetailWritePlatformService.persistPaymentDetail(paymentDetail);
        }

        final LoanTransaction loanTransaction = this.loanAccountDomainService.creditBalanceRefund(loan, transactionDate, transactionAmount,
                noteText, externalId, paymentDetail);

        return new CommandProcessingResultBuilder() //
                .withEntityId(loanTransaction.getId()) //
                .withEntityExternalId(loanTransaction.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withCommandId(command.commandId()) //
                .with(changes) //
                .build();

    }

    @Override
    @Transactional
    public CommandProcessingResult markLoanAsFraud(Long loanId, JsonCommand command) {
        this.loanTransactionValidator.validateMarkAsFraudLoan(command.json());

        Loan loan = this.loanAssembler.assembleFrom(loanId);
        final Map<String, Object> changes = new LinkedHashMap<>();
        final boolean fraud = command.booleanPrimitiveValueOfParameterNamed(LoanApiConstants.FRAUD_ATTRIBUTE_NAME);
        if (loan.isFraud() != fraud) {
            loan.markAsFraud(fraud);
            this.loanRepository.save(loan);
            changes.put(LoanApiConstants.FRAUD_ATTRIBUTE_NAME, fraud);
        }

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(loan.getId()) //
                .withEntityExternalId(loan.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes) //
                .build();
    }

    @Override
    @Transactional
    public CommandProcessingResult markReadyForComite(Long loanId, JsonCommand command) {
        Loan loan = this.loanAssembler.assembleFrom(loanId);
        if (loan.isApproved()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.cannot.mark.ready.for.comite.already.approved",
                    "Loan is already approved. Cannot mark as ready for comité.");
        }
        final boolean desired = command.parameterExists("readyForComite") ? command.booleanPrimitiveValueOfParameterNamed("readyForComite")
                : true;
        if (!desired && LoanComiteMembership.containsLoan(this.jdbcTemplate, loanId)) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.cannot.unmark.ready.for.comite.in.session",
                    "Loan is already part of a comité session and can no longer be unmarked.");
        }
        final Map<String, Object> changes = new LinkedHashMap<>();
        if (desired && !loan.isReadyForComite()) {
            String snapshotJson = loanOriginalApprovalSubmissionSnapshotHelper.buildSnapshotJson(loanId);
            loan.setOriginalApprovalSubmission(snapshotJson);
            loan.setReadyForComite(true);
            this.loanRepository.save(loan);
            changes.put("readyForComite", true);
            changes.put("originalApprovalSubmission", true);
        } else if (!desired && loan.isReadyForComite()) {
            loan.setReadyForComite(false);
            loan.setOriginalApprovalSubmission(null);
            this.loanRepository.save(loan);
            changes.put("readyForComite", false);
            changes.put("originalApprovalSubmission", false);
        }
        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(loan.getId()) //
                .withEntityExternalId(loan.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes) //
                .build();
    }

    @Override
    @Transactional
    public CommandProcessingResult makeLoanRefund(Long loanId, JsonCommand command) {

        this.loanTransactionValidator.validateNewRefundTransaction(command.json());

        final LocalDate transactionDate = command.localDateValueOfParameterNamed("transactionDate");
        ExternalId externalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

        // checkRefundDateIsAfterAtLeastOneRepayment(loanId, transactionDate);

        final BigDecimal transactionAmount = command.bigDecimalValueOfParameterNamed("transactionAmount");
        checkIfLoanIsPaidInAdvance(loanId, transactionAmount);

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionDate", command.stringValueOfParameterNamed("transactionDate"));
        changes.put("transactionAmount", command.stringValueOfParameterNamed("transactionAmount"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());
        changes.put(LoanApiConstants.externalIdParameterName, externalId);

        final String noteText = command.stringValueOfParameterNamed("note");
        if (StringUtils.isNotBlank(noteText)) {
            changes.put("note", noteText);
        }

        final PaymentDetail paymentDetail = this.paymentDetailWritePlatformService.createAndPersistPaymentDetailOrDefault(command, changes,
                "EXTERNAL");

        final CommandProcessingResultBuilder commandProcessingResultBuilder = new CommandProcessingResultBuilder();

        LoanTransaction loanTransaction = this.loanAccountDomainService.makeRefundForActiveLoan(loanId, commandProcessingResultBuilder,
                transactionDate, transactionAmount, paymentDetail, noteText, externalId);

        return commandProcessingResultBuilder //
                .withCommandId(command.commandId()) //
                .withLoanId(loanId) //
                .withEntityId(loanTransaction.getId()) //
                .withEntityExternalId(loanTransaction.getExternalId()) //
                .with(changes) //
                .build();

    }

    private void checkIfLoanIsPaidInAdvance(final Long loanId, final BigDecimal transactionAmount) {
        BigDecimal overpaid = this.loanReadPlatformService.retrieveTotalPaidInAdvance(loanId).getPaidInAdvance();

        if (overpaid == null || overpaid.compareTo(BigDecimal.ZERO) == 0 || transactionAmount.floatValue() > overpaid.floatValue()) {
            if (overpaid == null) {
                overpaid = BigDecimal.ZERO;
            }
            throw new InvalidPaidInAdvanceAmountException(overpaid.toPlainString());
        }
    }

    private AppUser getAppUserIfPresent() {
        AppUser user = null;
        if (this.context != null) {
            user = this.context.getAuthenticatedUserIfPresent();
        }
        return user;
    }

    @Override
    @Transactional
    public CommandProcessingResult undoLastLoanDisbursal(Long loanId, JsonCommand command) {
        Loan loan = this.loanAssembler.assembleFrom(loanId);
        try (var reversal = disbursalReversalService.prepare(loan, command, true)) {
            CommandProcessingResult result = performUndoLastLoanDisbursal(loanId, command);
            disbursalReversalService.finish(loan);
            return result;
        }
    }

    private CommandProcessingResult performUndoLastLoanDisbursal(Long loanId, JsonCommand command) {
        Loan loan = this.loanAssembler.assembleFrom(loanId);
        final LocalDate recalculateFromDate = loan.getLastRepaymentDate();
        validateIsMultiDisbursalLoanAndDisbursedMoreThanOneTranche(loan);
        checkClientOrGroupActive(loan);
        if (loan.isChargedOff()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.is.charged.off",
                    "Undo Loan: " + loanId + " last disbursement is not allowed. Loan Account is Charged-off", loanId);
        }
        businessEventNotifierService.notifyPreBusinessEvent(new LoanUndoLastDisbursalBusinessEvent(loan));

        ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFromDate);

        loanDownPaymentTransactionValidator.validateAccountStatus(loan, LoanEvent.LOAN_DISBURSAL_UNDO_LAST);
        loanTransactionValidator.validateActivityNotBeforeClientOrGroupTransferDate(loan, LoanEvent.LOAN_DISBURSAL_UNDO_LAST,
                loan.getDisbursementDate());
        final Map<String, Object> changes = undoLastDisbursal(scheduleGeneratorDTO, loan);

        if (!changes.isEmpty()) {
            loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
            loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
            if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
                loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
            }
            createNote(loan, command, changes);
            businessEventNotifierService.notifyPostBusinessEvent(new LoanUndoLastDisbursalBusinessEvent(loan));
        }

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(loan.getId()) //
                .withEntityExternalId(loan.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .with(changes) //
                .build();
    }

    @Override
    @Transactional
    public CommandProcessingResult forecloseLoan(final Long loanId, final JsonCommand command) {
        final String json = command.json();
        final JsonElement element = fromApiJsonHelper.parse(json);
        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        final LocalDate transactionDate = this.fromApiJsonHelper.extractLocalDateNamed(LoanApiConstants.transactionDateParamName, element);
        final ExternalId externalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);
        this.loanTransactionValidator.validateLoanForeclosure(command.json());
        final Map<String, Object> changes = new LinkedHashMap<>();
        // Got changed to match with the rest of the APIs
        changes.put("dateFormat", command.dateFormat());
        changes.put("transactionDate", command.stringValueOfParameterNamed(LoanApiConstants.transactionDateParamName));
        changes.put("externalId", externalId);

        String noteText = this.fromApiJsonHelper.extractStringNamed(LoanApiConstants.noteParamName, element);
        LoanRescheduleRequest loanRescheduleRequest = null;
        for (LoanDisbursementDetails loanDisbursementDetails : loan.getDisbursementDetails()) {
            if (!DateUtils.isAfter(loanDisbursementDetails.expectedDisbursementDateAsLocalDate(), transactionDate)
                    && loanDisbursementDetails.actualDisbursementDate() == null) {
                final String defaultUserMessage = "The loan with undisbursed tranche before foreclosure cannot be foreclosed.";
                throw new LoanForeclosureException("loan.with.undisbursed.tranche.before.foreclosure.cannot.be.foreclosured",
                        defaultUserMessage, transactionDate);
            }
        }
        this.loanScheduleHistoryWritePlatformService.createAndSaveLoanScheduleArchive(loan.getRepaymentScheduleInstallments(), loan,
                loanRescheduleRequest);

        LoanTransaction foreclosureTransaction = this.loanAccountDomainService.foreCloseLoan(loan, transactionDate, noteText, externalId,
                changes);

        final CommandProcessingResultBuilder commandProcessingResultBuilder = new CommandProcessingResultBuilder();
        return commandProcessingResultBuilder //
                .withLoanId(loanId) //
                .withEntityId(foreclosureTransaction.getId()) //
                .withEntityExternalId(foreclosureTransaction.getExternalId()) //
                .with(changes) //
                .build();
    }

    @Override
    @Transactional
    public CommandProcessingResult chargeOff(JsonCommand command) {
        loanTransactionValidator.validateChargeOffTransaction(command.json());

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put(LoanApiConstants.transactionDateParamName,
                command.stringValueOfParameterNamed(LoanApiConstants.transactionDateParamName));
        changes.put(LoanApiConstants.localeParameterName, command.locale());
        changes.put(LoanApiConstants.dateFormatParameterName, command.dateFormat());
        final LocalDate transactionDate = command.localDateValueOfParameterNamed(LoanApiConstants.transactionDateParamName);
        final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);
        final AppUser currentUser = getAppUserIfPresent();

        Loan loan = loanAssembler.assembleFrom(command.getLoanId());
        final Long loanId = loan.getId();
        if (!loan.isOpen()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.is.not.active",
                    "Loan: " + loanId + " Charge-off is not allowed. Loan Account is not Active", loanId);
        }
        if (loan.isChargedOff()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.is.already.charged.off",
                    "Loan: " + loanId + " is already charged-off", loanId);
        }
        if (DateUtils.isBefore(transactionDate, loan.getLastUserTransactionDate())) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.charge.off.is.before.than.the.last.user.transaction",
                    "Loan: " + loanId + " charge-off cannot be executed. User transaction was found after the charge-off transaction date!",
                    loanId);
        }
        if (DateUtils.isDateInTheFuture(transactionDate)) {
            final String errorMessage = "The transaction date cannot be in the future.";
            throw new GeneralPlatformDomainRuleException("error.msg.loan.transaction.cannot.be.a.future.date", errorMessage,
                    transactionDate);
        }

        if (loan.hasMonetaryActivityAfter(transactionDate)) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.monetary.transactions.after.charge.off",
                    "Loan: " + loanId + " charge-off cannot be executed. Loan has monetary activity after the charge-off transaction date!",
                    loanId);
        }

        businessEventNotifierService.notifyPreBusinessEvent(new LoanChargeOffPreBusinessEvent(loan));

        if (command.hasParameter(LoanApiConstants.chargeOffReasonIdParamName)) {
            Long chargeOffReasonId = command.longValueOfParameterNamed(LoanApiConstants.chargeOffReasonIdParamName);
            CodeValue chargeOffReason = this.codeValueRepository
                    .findOneByCodeNameAndIdWithNotFoundDetection(LoanApiConstants.CHARGE_OFF_REASONS, chargeOffReasonId);
            changes.put(LoanApiConstants.chargeOffReasonIdParamName, chargeOffReasonId);
            loan.markAsChargedOff(transactionDate, currentUser, chargeOffReason);
        } else {
            loan.markAsChargedOff(transactionDate, currentUser, null);
        }

        loan.getLoanTransactions().stream().filter(lt -> lt.isAccrual() || lt.isAccrualAdjustment())
                .filter(transaction -> loan.getLoanProductRelatedDetail().isInterestRecognitionOnDisbursementDate()
                        ? !DateUtils.isBefore(transaction.getTransactionDate(), transactionDate)
                        : DateUtils.isAfter(transaction.getTransactionDate(), transactionDate))
                .forEach(transaction -> {
                    transaction.reverse();
                    journalEntryPoster.postJournalEntriesForLoanTransaction(transaction, false, false);
                    final LoanAdjustTransactionBusinessEvent.Data data = new LoanAdjustTransactionBusinessEvent.Data(transaction);
                    businessEventNotifierService.notifyPostBusinessEvent(new LoanAdjustTransactionBusinessEvent(data));
                });

        final LoanTransaction chargeOffTransaction = LoanTransaction.chargeOff(loan, transactionDate, txnExternalId);

        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            if (loan.isCumulativeSchedule()) {
                final ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, null, null);
                loanScheduleService.regenerateRepaymentScheduleWithInterestRecalculation(loan, scheduleGeneratorDTO);
            }
            reprocessLoanTransactionsService.reprocessTransactions(loan, List.of(chargeOffTransaction));
            loan.addLoanTransaction(chargeOffTransaction);
        } else {
            reprocessLoanTransactionsService.processLatestTransaction(chargeOffTransaction, loan);
            loan.addLoanTransaction(chargeOffTransaction);
        }
        loanTransactionRepository.saveAndFlush(chargeOffTransaction);
        journalEntryPoster.postJournalEntriesForLoanTransaction(chargeOffTransaction, false, false);

        saveAndFlushLoanWithDataIntegrityViolationChecks(loan);

        String noteText = command.stringValueOfParameterNamed(LoanApiConstants.noteParameterName);
        if (StringUtils.isNotBlank(noteText)) {
            changes.put(LoanApiConstants.noteParameterName, noteText);
            final Note note = Note.loanTransactionNote(loan, chargeOffTransaction, noteText);
            this.noteRepository.save(note);
        }

        businessEventNotifierService.notifyPostBusinessEvent(new LoanChargeOffPostBusinessEvent(chargeOffTransaction));
        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(chargeOffTransaction.getId()) //
                .withEntityExternalId(chargeOffTransaction.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(command.getLoanId()) //
                .with(changes).build();
    }

    @Override
    @Transactional
    public CommandProcessingResult undoChargeOff(JsonCommand command) {
        this.loanTransactionValidator.validateUndoChargeOff(command.json());
        final Long loanId = command.getLoanId();
        final Loan loan = this.loanAssembler.assembleFrom(loanId);
        checkClientOrGroupActive(loan);
        if (!loan.isOpen()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.is.not.active",
                    "Loan: " + loanId + " Undo Charge-off is not allowed. Loan Account is not Active", loanId);
        }
        if (!loan.isChargedOff()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.is.not.charged.off", "Loan: " + loanId + " is not charged-off",
                    loanId);
        }
        LoanTransaction chargedOffTransaction = loan.findChargedOffTransaction();
        if (chargedOffTransaction == null) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.charge.off.transaction.not.found",
                    "Loan: " + loanId + " charge-off transaction was not found", loanId);
        }
        if (!chargedOffTransaction.equals(loan.getLastUserTransaction())) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.charge.off.is.not.the.last.user.transaction",
                    "Loan: " + loanId + " charge-off cannot be undone. User transaction was found after charge-off!", loanId);
        }
        businessEventNotifierService.notifyPreBusinessEvent(new LoanUndoChargeOffBusinessEvent(chargedOffTransaction));

        // check if reversalExternalId is provided
        final String reversalExternalId = command.stringValueOfParameterNamedAllowingNull(LoanApiConstants.REVERSAL_EXTERNAL_ID_PARAMNAME);
        final ExternalId reversalTxnExternalId = ExternalIdFactory.produce(reversalExternalId);

        loanChargeValidator.validateRepaymentTypeTransactionNotBeforeAChargeRefund(chargedOffTransaction.getLoan(), chargedOffTransaction,
                "reversed");
        chargedOffTransaction.reverse(reversalTxnExternalId);
        chargedOffTransaction.manuallyAdjustedOrReversed();

        loan.liftChargeOff();
        loanTransactionRepository.saveAndFlush(chargedOffTransaction);
        journalEntryPoster.postJournalEntriesForLoanTransaction(chargedOffTransaction, false, false);

        final ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, null, null);
        if (loan.isCumulativeSchedule() && loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanScheduleService.regenerateRepaymentScheduleWithInterestRecalculation(loan, scheduleGeneratorDTO);
        } else if (loan.isProgressiveSchedule()) {
            loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
        }

        reprocessLoanTransactionsService.reprocessTransactions(loan);

        saveLoanWithDataIntegrityViolationChecks(loan);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanUndoChargeOffBusinessEvent(chargedOffTransaction));

        return new CommandProcessingResultBuilder() //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loanId) //
                .withEntityId(chargedOffTransaction.getId()) //
                .withEntityExternalId(chargedOffTransaction.getExternalId()) //
                .build();
    }

    @Override
    public CommandProcessingResult makeRefund(final Long loanId, final LoanTransactionType loanTransactionType, final JsonCommand command) {
        // API rule validations
        this.loanTransactionValidator.validateRefund(command.json());

        final LocalDate transactionDate = command.localDateValueOfParameterNamed("transactionDate");
        final BigDecimal transactionAmount = command.bigDecimalValueOfParameterNamed("transactionAmount");
        final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionDate", command.stringValueOfParameterNamed("transactionDate"));
        changes.put("transactionAmount", command.stringValueOfParameterNamed("transactionAmount"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());
        changes.put(LoanApiConstants.externalIdParameterName, txnExternalId);

        Loan loan = this.loanAssembler.assembleFrom(loanId);
        // Build loan schedule generator dto
        LocalDate recalculateFrom = loan.isInterestBearingAndInterestRecalculationEnabled() ? transactionDate : null;
        final ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom, null);
        // Domain rule validations
        this.loanTransactionValidator.validateRefund(loan, loanTransactionType, transactionDate, scheduleGeneratorDTO);
        // Create payment details
        final PaymentDetail paymentDetail = this.paymentDetailWritePlatformService.createAndPersistPaymentDetailOrDefault(command, changes,
                loanTransactionType == LoanTransactionType.REFUND ? "EXTERNAL" : "INTERNAL_TRANSFER");
        // Create note
        createNote(loan, command, changes);
        // Create refund transaction(s)
        final Boolean interestRefundCalculation = command.booleanObjectValueOfParameterNamed("interestRefundCalculation");
        Pair<LoanTransaction, LoanTransaction> refundTransactions = loanAccountDomainService.makeRefund(loan, scheduleGeneratorDTO,
                loanTransactionType, transactionDate, transactionAmount, paymentDetail, txnExternalId, interestRefundCalculation);
        LoanTransaction refundTransaction = refundTransactions.getLeft();
        LoanTransaction interestRefundTransaction = refundTransactions.getRight();
        // Accrual reprocessing
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
            loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
        }

        loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
        // Calculate and apply delinquency tag (if applicable)
        loanAccountDomainService.setLoanDelinquencyTag(loan, transactionDate);
        // disable all active standing orders linked to this loan if status
        // changes to closed
        loanAccountDomainService.disableStandingInstructionsLinkedToClosedLoan(loan);
        //// Mark Post Dated Check as paid., Do we need this for refund?
        loanAccountDomainService.updateAndSavePostDatedChecksForIndividualAccount(loan, refundTransaction);
        if (interestRefundTransaction != null) {
            loanAccountDomainService.updateAndSavePostDatedChecksForIndividualAccount(loan, interestRefundTransaction);
        }
        // Collateral management
        loanAccountDomainService.updateAndSaveLoanCollateralTransactionsForIndividualAccounts(loan, refundTransaction);
        if (interestRefundTransaction != null) {
            loanAccountDomainService.updateAndSaveLoanCollateralTransactionsForIndividualAccounts(loan, interestRefundTransaction);
        }
        // Raise business events
        loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan, loan.isInterestBearingAndInterestRecalculationEnabled(),
                true);

        journalEntryPoster.postJournalEntriesForLoanTransaction(refundTransaction, false, false);
        if (interestRefundTransaction != null) {
            journalEntryPoster.postJournalEntriesForLoanTransaction(interestRefundTransaction, false, false);
        }
        businessEventNotifierService.notifyPostBusinessEvent(new LoanBalanceChangedBusinessEvent(loan));

        Long entityId = refundTransaction.getId();
        ExternalId entityExternalId = refundTransaction.getExternalId();
        Long subEntityId = interestRefundTransaction != null ? interestRefundTransaction.getId() : null;
        ExternalId subEntityExternalId = interestRefundTransaction != null ? interestRefundTransaction.getExternalId() : null;
        return new CommandProcessingResultBuilder().withCommandId(command.commandId()) //
                .withLoanId(loan.getId()) //
                .withEntityId(entityId) //
                .withEntityExternalId(entityExternalId) //
                .withSubEntityId(subEntityId)//
                .withSubEntityExternalId(subEntityExternalId)//
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .with(changes) //
                .build();
    }

    @Transactional
    @Override
    public CommandProcessingResult makeManualInterestRefund(final Long loanId, final Long transactionId, final JsonCommand command) {
        loanTransactionValidator.validateManualInterestRefundTransaction(command.json());
        Loan loan = loanAssembler.assembleFrom(loanId);
        if (loan == null) {
            throw new LoanNotFoundException(loanId);
        }
        final LoanTransaction targetTransaction = this.loanTransactionRepository.findByIdAndLoanId(transactionId, loanId)
                .orElseThrow(() -> new LoanTransactionNotFoundException(transactionId, loanId));

        final LocalDate transactionDate = targetTransaction.getDateOf();
        if (!(targetTransaction.isMerchantIssuedRefund() || targetTransaction.isPayoutRefund())) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.transaction.not.refund.type",
                    "Target transaction must be Merchant Issued Refund or Payout Refund");
        }
        if (targetTransaction.isReversed()) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.transaction.reversed", "Target transaction is already reversed");
        }
        boolean alreadyHasInterestRefund = loan.getLoanTransactions().stream()
                .anyMatch(txn -> txn.isInterestRefund()
                        && !txn.getLoanTransactionRelations(rel -> rel.getToTransaction().equals(targetTransaction)).isEmpty()
                        && !txn.isReversed());
        if (alreadyHasInterestRefund) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.transaction.interest.refund.already.exists",
                    "Interest Refund already exists for this transaction");
        }
        final BigDecimal amount = command.bigDecimalValueOfParameterNamed("transactionAmount");
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.transaction.interest.refund.amount.invalid",
                    "Amount must be provided and positive");
        }

        final boolean shouldCreateInterestRefundTransaction = loan.getLoanProductRelatedDetail().getSupportedInterestRefundTypes().stream()
                .map(LoanSupportedInterestRefundTypes::getTransactionType)
                .anyMatch(transactionType -> transactionType.equals(targetTransaction.getTypeOf()));
        if (!shouldCreateInterestRefundTransaction) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.transaction.interest.refund.not.supported",
                    "Interest Refund calculation is not supported for this loan");
        }
        final ExternalId txnExternalId = externalIdFactory.createFromCommand(command, LoanApiConstants.externalIdParameterName);

        final Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("transactionAmount", command.stringValueOfParameterNamed("transactionAmount"));
        changes.put("locale", command.locale());
        changes.put("dateFormat", command.dateFormat());
        changes.put(LoanApiConstants.externalIdParameterName, txnExternalId);

        final LocalDate recalculateFrom = loan.isInterestBearingAndInterestRecalculationEnabled() ? transactionDate : null;
        final ScheduleGeneratorDTO scheduleGeneratorDTO = this.loanUtilService.buildScheduleGeneratorDTO(loan, recalculateFrom, null);

        this.loanTransactionValidator.validateRefund(loan, LoanTransactionType.INTEREST_REFUND, transactionDate, scheduleGeneratorDTO);

        final PaymentDetail paymentDetail = this.paymentDetailWritePlatformService.createAndPersistPaymentDetail(command, changes);

        createNote(loan, command, changes);

        final LoanTransaction interestRefundTxn = loanAccountDomainService.createManualInterestRefundWithAmount(loan, targetTransaction,
                amount, paymentDetail, txnExternalId);

        interestRefundTxn.getLoanTransactionRelations().add(
                LoanTransactionRelation.linkToTransaction(interestRefundTxn, targetTransaction, LoanTransactionRelationTypeEnum.RELATED));

        final boolean isTransactionChronologicallyLatest = loanTransactionService.isChronologicallyLatestRepaymentOrWaiver(loan,
                interestRefundTxn);
        final LoanRepaymentScheduleInstallment currentInstallment = loan.fetchLoanRepaymentScheduleInstallmentByDueDate(transactionDate);

        final boolean processLatest = isTransactionChronologicallyLatest //
                && !loan.isForeclosure() //
                && !loan.hasChargesAffectedByBackdatedRepaymentLikeTransaction(interestRefundTxn) //
                && loanTransactionProcessingService.canProcessLatestTransactionOnly(loan, interestRefundTxn, currentInstallment); //
        if (processLatest) {
            loanTransactionProcessingService.processLatestTransaction(loan.getTransactionProcessingStrategyCode(), interestRefundTxn,
                    new TransactionCtx(loan.getCurrency(), loan.getRepaymentScheduleInstallments(), loan.getActiveCharges(),
                            new MoneyHolder(loan.getTotalOverpaidAsMoney()), null));
            loan.addLoanTransaction(interestRefundTxn);
        } else {
            if (loan.isCumulativeSchedule() && loan.isInterestBearingAndInterestRecalculationEnabled()) {
                loanScheduleService.regenerateRepaymentScheduleWithInterestRecalculation(loan, scheduleGeneratorDTO);
            } else if (loan.isProgressiveSchedule()) {
                loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
            }
            loan.addLoanTransaction(interestRefundTxn);
            reprocessLoanTransactionsService.reprocessTransactions(loan);
        }

        // Update outstanding loan balances
        loanBalanceService.updateLoanOutstandingBalances(loan);

        loanAccountService.saveLoanTransactionWithDataIntegrityViolationChecks(interestRefundTxn);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanTransactionInterestRefundPostBusinessEvent(interestRefundTxn));

        // Accrual reprocessing
        if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanAccrualsProcessingService.reprocessExistingAccruals(loan, true);
            loanAccrualsProcessingService.processIncomePostingAndAccruals(loan, true);
        }

        loan = saveAndFlushLoanWithDataIntegrityViolationChecks(loan);
        loanAccountDomainService.setLoanDelinquencyTag(loan, transactionDate);
        loanAccountDomainService.disableStandingInstructionsLinkedToClosedLoan(loan);

        loanAccountDomainService.updateAndSavePostDatedChecksForIndividualAccount(loan, interestRefundTxn);
        loanAccountDomainService.updateAndSaveLoanCollateralTransactionsForIndividualAccounts(loan, interestRefundTxn);

        loanAccrualsProcessingService.processAccrualsOnInterestRecalculation(loan, loan.isInterestBearingAndInterestRecalculationEnabled(),
                true);

        journalEntryPoster.postJournalEntriesForLoanTransaction(interestRefundTxn, false, false);
        businessEventNotifierService.notifyPostBusinessEvent(new LoanBalanceChangedBusinessEvent(loan));

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withLoanId(loan.getId()) //
                .withEntityId(interestRefundTxn.getId()) //
                .withEntityExternalId(interestRefundTxn.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .with(changes) //
                .build();
    }

    public void handleChargebackTransaction(final Loan loan, LoanTransaction chargebackTransaction) {
        loanTransactionValidator.validateIfTransactionIsChargeback(chargebackTransaction);

        if (loan.isInterestBearing() && loan.isInterestRecalculationEnabled()) {
            loan.addLoanTransaction(chargebackTransaction);
            reprocessLoanTransactionsService.reprocessTransactions(loan);
        } else {
            loan.addLoanTransaction(chargebackTransaction);
            loanTransactionProcessingService.processLatestTransaction(loan.getTransactionProcessingStrategyCode(), chargebackTransaction,
                    new TransactionCtx(loan.getCurrency(), loan.getRepaymentScheduleInstallments(), loan.getActiveCharges(),
                            new MoneyHolder(loan.getTotalOverpaidAsMoney()), null));
        }
        loanLifecycleStateMachine.determineAndTransition(loan, chargebackTransaction.getTransactionDate());
    }

    private void validateIsMultiDisbursalLoanAndDisbursedMoreThanOneTranche(Loan loan) {
        if (!loan.isMultiDisburmentLoan()) {
            final String errorMessage = "loan.product.does.not.support.multiple.disbursals.cannot.undo.last.disbursal";
            throw new LoanMultiDisbursementException(errorMessage);
        }
        int trancheDisbursedCount = 0;
        for (LoanDisbursementDetails disbursementDetails : loan.getDisbursementDetails()) {
            if (disbursementDetails.actualDisbursementDate() != null) {
                trancheDisbursedCount++;
            }
        }
        if (trancheDisbursedCount <= 1) {
            final String errorMessage = "tranches.should.be.disbursed.more.than.one.to.undo.last.disbursal";
            throw new LoanMultiDisbursementException(errorMessage);
        }
    }

    private void syncExpectedDateWithActualDisbursementDate(final Loan loan, LocalDate actualDisbursementDate) {
        if (!loan.getExpectedDisbursedOnLocalDate().equals(actualDisbursementDate)) {
            throw new DateMismatchException(actualDisbursementDate, loan.getExpectedDisbursedOnLocalDate());
        }
    }

    private void validateTransactionsForTransfer(final Loan loan, final LocalDate transferDate) {
        for (LoanTransaction transaction : loan.getLoanTransactions()) {
            if ((DateUtils.isEqual(transferDate, transaction.getTransactionDate())
                    && DateUtils.isEqual(transferDate, transaction.getSubmittedOnDate()))
                    || DateUtils.isBefore(transferDate, transaction.getTransactionDate())) {
                throw new GeneralPlatformDomainRuleException(TransferApiConstants.transferClientLoanException,
                        TransferApiConstants.transferClientLoanExceptionMessage, transaction.getTransactionDate(), transferDate);
            }
        }
    }

    private Map<String, Object> undoDisbursal(final Loan loan, final ScheduleGeneratorDTO scheduleGeneratorDTO) {
        final Map<String, Object> actualChanges = new LinkedHashMap<>();
        final LoanStatus currentStatus = loan.getStatus();
        final LoanStatus statusEnum = this.loanLifecycleStateMachine.dryTransition(LoanEvent.LOAN_DISBURSAL_UNDO, loan);
        if (!statusEnum.hasStateOf(currentStatus)) {
            this.loanLifecycleStateMachine.transition(LoanEvent.LOAN_DISBURSAL_UNDO, loan); // tis will update the loan
                                                                                            // status
            actualChanges.put(PARAM_STATUS, LoanEnumerations.status(loan.getLoanStatus()));

            final LocalDate actualDisbursementDate = loan.getDisbursementDate();
            final boolean isScheduleRegenerateRequired = loan.isActualDisbursedOnDateEarlierOrLaterThanExpected(actualDisbursementDate);
            loan.setActualDisbursementDate(null);
            loan.setDisbursedBy(null);
            loan.setLastClosedBusinessDate(null);
            final boolean isDisbursedAmountChanged = !MathUtil.isEqualTo(loan.getApprovedPrincipal(),
                    loan.getLoanRepaymentScheduleDetail().getPrincipal().getAmount());
            loan.getLoanRepaymentScheduleDetail().setPrincipal(loan.getApprovedPrincipal());
            // Remove All the Disbursement Details If the Loan Product is disabled and exists one
            if (loan.loanProduct().isDisallowExpectedDisbursements() && !loan.getDisbursementDetails().isEmpty()) {
                for (LoanDisbursementDetails disbursementDetail : loan.getAllDisbursementDetails()) {
                    disbursementDetail.reverse();
                }
            } else {
                for (final LoanDisbursementDetails details : loan.getDisbursementDetails()) {
                    details.updateActualDisbursementDate(null);
                }
            }
            final boolean isEmiAmountChanged = !loan.getLoanTermVariations().isEmpty();
            updateLoanToPreDisbursalState(loan);
            if (isScheduleRegenerateRequired || isDisbursedAmountChanged || isEmiAmountChanged
                    || loan.isInterestBearingAndInterestRecalculationEnabled()) {
                // clear off actual disbusrement date so schedule regeneration
                // uses expected date.

                loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
                if (isDisbursedAmountChanged) {
                    loan.updateSummaryWithTotalFeeChargesDueAtDisbursement(loan.deriveSumTotalOfChargesDueAtDisbursement());
                }
            } else if (loan.isPeriodicAccrualAccountingEnabledOnLoanProduct()) {
                for (final LoanRepaymentScheduleInstallment period : loan.getRepaymentScheduleInstallments()) {
                    period.resetAccrualComponents();
                }
            }

            if (loan.isTopup()) {
                loan.getLoanTopupDetails().setAccountTransferDetails(null);
                loan.getLoanTopupDetails().setTopupAmount(null);
            }

            final LocalDate dateForNetDisbursal = loan.getExpectedDisbursementDate() != null ? loan.getExpectedDisbursementDate()
                    : DateUtils.getBusinessLocalDate();
            final BigDecimal totalDueAtDisbursement = loanChargeService.deriveSumTotalChargesDueAtDisbursementForNetDisbursal(loan,
                    dateForNetDisbursal);
            loan.setNetDisbursalAmount(loan.getApprovedPrincipal().subtract(totalDueAtDisbursement));
            actualChanges.put(ACTUAL_DISBURSEMENT_DATE, "");
            loanBalanceService.updateLoanSummaryDerivedFields(loan);
        }

        return actualChanges;
    }

    public void updateLoanToPreDisbursalState(final Loan loan) {
        loan.setActualDisbursementDate(null);
        loan.setDisbursedBy(null);
        loan.setAccruedTill(null);
        reverseExistingTransactions(loan);
        BigDecimal principalForScheduleRegeneration = loan.getApprovedPrincipal();

        for (final LoanCharge charge : loan.getActiveCharges()) {
            if (charge.isOverdueInstallmentCharge()) {
                charge.setActive(false);
            } else {
                charge.resetToOriginal(loan.loanCurrency());
            }
        }

        loan.getLoanRepaymentScheduleDetail().setPrincipal(principalForScheduleRegeneration);

        final List<LoanRepaymentScheduleInstallment> installments = loan.getRepaymentScheduleInstallments();
        for (final LoanRepaymentScheduleInstallment currentInstallment : installments) {
            currentInstallment.resetDerivedComponents();
        }

        for (LoanTermVariations variations : loan.getLoanTermVariations()) {
            if (variations.getOnLoanStatus().equals(LoanStatus.ACTIVE.getValue())) {
                variations.markAsInactive();
            }
        }

        final LoanRepaymentScheduleProcessingWrapper wrapper = new LoanRepaymentScheduleProcessingWrapper();
        wrapper.reprocess(loan.getCurrency(), loan.getDisbursementDate(), loan.getRepaymentScheduleInstallments(), loan.getActiveCharges());

        loanBalanceService.refreshSummaryAndBalancesForDisbursedLoan(loan);
    }

    private void reverseExistingTransactions(final Loan loan) {
        final Collection<LoanTransaction> retainTransactions = new ArrayList<>();
        for (final LoanTransaction transaction : loan.getLoanTransactions()) {
            var reversal = LoanDisbursalReversalContext.current();
            if (reversal != null && reversal.appliesTo(loan.getId())
                    && (transaction.isReversed() || !reversal.selects(transaction.getId()))) {
                if (transaction.getId() != null) {
                    retainTransactions.add(transaction);
                }
                continue;
            }
            if (RefinancingUndoContext.permits(loan.getId()) && transaction.isReversed()) {
                if (transaction.getId() != null) {
                    retainTransactions.add(transaction);
                }
                continue;
            }
            loanChargeValidator.validateRepaymentTypeTransactionNotBeforeAChargeRefund(transaction.getLoan(), transaction, "reversed");
            transaction.reverse();
            journalEntryPoster.postJournalEntriesForLoanTransaction(transaction, false, false);
            if (transaction.getId() != null) {
                retainTransactions.add(transaction);
            }
        }
        loan.getLoanTransactions().retainAll(retainTransactions);
    }

    private Optional<LoanTransaction> closeAsWrittenOff(final Loan loan, final JsonCommand command, final Map<String, Object> changes,
            final AppUser currentUser, final ScheduleGeneratorDTO scheduleGeneratorDTO) {
        closeDisbursements(loan, scheduleGeneratorDTO);

        final LocalDate writtenOffOnLocalDate = command.localDateValueOfParameterNamed(TRANSACTION_DATE);
        loan.setClosedOnDate(writtenOffOnLocalDate);
        loan.setWrittenOffOnDate(writtenOffOnLocalDate);
        loan.setClosedBy(currentUser);
        final LoanStatus statusEnum = loanLifecycleStateMachine.dryTransition(LoanEvent.WRITE_OFF_OUTSTANDING, loan);

        if (statusEnum.hasStateOf(loan.getStatus())) {
            return Optional.empty();
        }

        final String txnExternalId = command.stringValueOfParameterNamedAllowingNull(EXTERNAL_ID);

        ExternalId externalId = ExternalIdFactory.produce(txnExternalId);

        if (externalId.isEmpty() && TemporaryConfigurationServiceContainer.isExternalIdAutoGenerationEnabled()) {
            externalId = ExternalId.generate();
        }

        changes.put(CLOSED_ON_DATE, command.stringValueOfParameterNamed(TRANSACTION_DATE));
        changes.put(WRITTEN_OFF_ON_DATE, command.stringValueOfParameterNamed(TRANSACTION_DATE));
        changes.put("externalId", externalId);

        if (DateUtils.isBefore(writtenOffOnLocalDate, loan.getDisbursementDate())) {
            final String errorMessage = "The date on which a loan is written off cannot be before the loan disbursement date: "
                    + loan.getDisbursementDate().toString();
            throw new InvalidLoanStateTransitionException("writeoff", "cannot.be.before.submittal.date", errorMessage,
                    writtenOffOnLocalDate, loan.getDisbursementDate());
        }

        if (DateUtils.isDateInTheFuture(writtenOffOnLocalDate)) {
            final String errorMessage = "The date on which a loan is written off cannot be in the future.";
            throw new InvalidLoanStateTransitionException("writeoff", "cannot.be.a.future.date", errorMessage, writtenOffOnLocalDate);
        }

        final LoanTransaction loanTransaction = LoanTransaction.writeoff(loan, loan.getOffice(), writtenOffOnLocalDate, externalId);
        LocalDate lastTransactionDate = loan.getLastUserTransactionDate();
        if (DateUtils.isAfter(lastTransactionDate, writtenOffOnLocalDate)) {
            final String errorMessage = "The date of the writeoff transaction must occur on or after previous transactions.";
            throw new InvalidLoanStateTransitionException("writeoff", "must.occur.on.or.after.other.transaction.dates", errorMessage,
                    writtenOffOnLocalDate);
        }

        if (loan.isInterestBearingAndInterestRecalculationEnabled()
                && DateUtils.isBeforeBusinessDate(loanTransaction.getTransactionDate())) {
            if (loan.isProgressiveSchedule()) {
                loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
            }
            loan.addLoanTransaction(loanTransaction);
            reprocessLoanTransactionsService.reprocessTransactions(loan);
        } else {
            loan.addLoanTransaction(loanTransaction);
            loanTransactionProcessingService.processLatestTransaction(loan.getTransactionProcessingStrategyCode(), loanTransaction,
                    new TransactionCtx(loan.getCurrency(), loan.getRepaymentScheduleInstallments(), loan.getActiveCharges(),
                            new MoneyHolder(loan.getTotalOverpaidAsMoney()), null));
        }
        loanBalanceService.updateLoanSummaryDerivedFields(loan);
        loanLifecycleStateMachine.transition(LoanEvent.WRITE_OFF_OUTSTANDING, loan);
        changes.put(PARAM_STATUS, LoanEnumerations.status(loan.getLoanStatus()));
        return Optional.of(loanTransaction);
    }

    private void closeDisbursements(final Loan loan, final ScheduleGeneratorDTO scheduleGeneratorDTO) {
        if (loan.isDisbursementAllowed() && loan.atLeastOnceDisbursed()) {
            loan.getLoanRepaymentScheduleDetail().setPrincipal(loan.getDisbursedAmount());
            loan.removeDisbursementDetail();
            if (loan.isCumulativeSchedule()) {
                if (loan.isInterestBearingAndInterestRecalculationEnabled()) {
                    loanScheduleService.regenerateRepaymentScheduleWithInterestRecalculation(loan, scheduleGeneratorDTO);
                } else {
                    loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
                }
            }
        }
    }

    private Optional<LoanTransaction> close(final Loan loan, final JsonCommand command, final Map<String, Object> changes,
            final ScheduleGeneratorDTO scheduleGeneratorDTO) {
        final LocalDate closureDate = command.localDateValueOfParameterNamed(TRANSACTION_DATE);
        final String txnExternalId = command.stringValueOfParameterNamedAllowingNull(EXTERNAL_ID);

        ExternalId externalId = ExternalIdFactory.produce(txnExternalId);
        if (externalId.isEmpty() && TemporaryConfigurationServiceContainer.isExternalIdAutoGenerationEnabled()) {
            externalId = ExternalId.generate();
        }

        loan.setClosedOnDate(closureDate);
        changes.put(CLOSED_ON_DATE, command.stringValueOfParameterNamed(TRANSACTION_DATE));

        if (DateUtils.isBefore(closureDate, loan.getDisbursementDate())) {
            final String errorMessage = "The date on which a loan is closed cannot be before the loan disbursement date: "
                    + loan.getDisbursementDate().toString();
            throw new InvalidLoanStateTransitionException("close", "cannot.be.before.submittal.date", errorMessage, closureDate,
                    loan.getDisbursementDate());
        }

        if (DateUtils.isDateInTheFuture(closureDate)) {
            final String errorMessage = "The date on which a loan is closed cannot be in the future.";
            throw new InvalidLoanStateTransitionException("close", "cannot.be.a.future.date", errorMessage, closureDate);
        }
        closeDisbursements(loan, scheduleGeneratorDTO);

        LoanTransaction loanTransaction = null;
        if (loan.isOpen()) {
            final Money totalOutstanding = loan.getSummary().getTotalOutstanding(loan.getCurrency());
            if (totalOutstanding.isGreaterThanZero() && loan.getInArrearsTolerance().isGreaterThanOrEqualTo(totalOutstanding)) {

                loan.setClosedOnDate(closureDate);
                final LoanStatus statusEnum = loanLifecycleStateMachine.dryTransition(LoanEvent.REPAID_IN_FULL, loan);
                if (!statusEnum.hasStateOf(loan.getStatus())) {
                    loanLifecycleStateMachine.transition(LoanEvent.REPAID_IN_FULL, loan);
                    changes.put(PARAM_STATUS, LoanEnumerations.status(loan.getLoanStatus()));
                }
                changes.put("externalId", externalId);
                loanTransaction = LoanTransaction.writeoff(loan, loan.getOffice(), closureDate, externalId);
                final boolean isLastTransaction = loanTransactionRepository.isChronologicallyLatest(loanTransaction.getTransactionDate(),
                        loan);
                if (!isLastTransaction) {
                    final String errorMessage = "The closing date of the loan must be on or after latest transaction date.";
                    throw new InvalidLoanStateTransitionException("close.loan", "must.occur.on.or.after.latest.transaction.date",
                            errorMessage, closureDate);
                }

                loan.addLoanTransaction(loanTransaction);
                loanTransactionProcessingService.processLatestTransaction(loan.getTransactionProcessingStrategyCode(), loanTransaction,
                        new TransactionCtx(loan.getCurrency(), loan.getRepaymentScheduleInstallments(), loan.getActiveCharges(),
                                new MoneyHolder(loan.getTotalOverpaidAsMoney()), null));

                loanBalanceService.updateLoanSummaryDerivedFields(loan);
            } else if (totalOutstanding.isGreaterThanZero()) {
                final String errorMessage = "A loan with money outstanding cannot be closed";
                throw new InvalidLoanStateTransitionException("close", "loan.has.money.outstanding", errorMessage,
                        totalOutstanding.toString());
            }
        }

        if (loanBalanceService.isOverPaid(loan)) {
            final Money totalLoanOverpayment = loanBalanceService.calculateTotalOverpayment(loan);
            if (totalLoanOverpayment.isGreaterThanZero() && loan.getInArrearsTolerance().isGreaterThanOrEqualTo(totalLoanOverpayment)) {
                // TODO - KW - technically should set somewhere that this loan
                // has 'overpaid' amount
                loan.setClosedOnDate(closureDate);
                final LoanStatus statusEnum = loanLifecycleStateMachine.dryTransition(LoanEvent.REPAID_IN_FULL, loan);
                if (!statusEnum.hasStateOf(loan.getStatus())) {
                    loanLifecycleStateMachine.transition(LoanEvent.REPAID_IN_FULL, loan);
                    changes.put(PARAM_STATUS, LoanEnumerations.status(loan.getLoanStatus()));
                }
            } else if (totalLoanOverpayment.isGreaterThanZero()) {
                final String errorMessage = "The loan is marked as 'Overpaid' and cannot be moved to 'Closed (obligations met).";
                throw new InvalidLoanStateTransitionException("close", "loan.is.overpaid", errorMessage, totalLoanOverpayment.toString());
            }
        }

        return Optional.ofNullable(loanTransaction);
    }

    private void updateDisbursementDateAndAmountForTranche(final Loan loan, final LoanDisbursementDetails disbursementDetails,
            final JsonCommand command, final Map<String, Object> actualChanges, final ScheduleGeneratorDTO scheduleGeneratorDTO) {
        final Locale locale = command.extractLocale();
        final BigDecimal principal = command.bigDecimalValueOfParameterNamed(LoanApiConstants.updatedDisbursementPrincipalParameterName,
                locale);
        final LocalDate expectedDisbursementDate = command
                .localDateValueOfParameterNamed(LoanApiConstants.updatedDisbursementDateParameterName);
        disbursementDetails.updateExpectedDisbursementDateAndAmount(expectedDisbursementDate, principal);
        actualChanges.put(LoanApiConstants.expectedDisbursementDateParameterName,
                command.stringValueOfParameterNamed(LoanApiConstants.expectedDisbursementDateParameterName));
        actualChanges.put(LoanApiConstants.disbursementIdParameterName,
                command.stringValueOfParameterNamed(LoanApiConstants.disbursementIdParameterName));
        actualChanges.put(LoanApiConstants.disbursementPrincipalParameterName,
                command.bigDecimalValueOfParameterNamed(LoanApiConstants.disbursementPrincipalParameterName, locale));

        loan.getLoanRepaymentScheduleDetail().setPrincipal(loan.getPrincipalAmountForRepaymentSchedule());

        if (loan.isCumulativeSchedule() && loan.isInterestBearingAndInterestRecalculationEnabled()) {
            loanScheduleService.regenerateRepaymentScheduleWithInterestRecalculation(loan, scheduleGeneratorDTO);
        } else if (loan.isProgressiveSchedule()) {
            loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
        }

        reprocessLoanTransactionsService.reprocessTransactions(loan);
    }

    private Map<String, Object> undoLastDisbursal(final ScheduleGeneratorDTO scheduleGeneratorDTO, final Loan loan) {
        final Map<String, Object> actualChanges = new LinkedHashMap<>();
        List<LoanTransaction> loanTransactions = loan.retrieveListOfTransactionsByType(LoanTransactionType.DISBURSEMENT);
        loanTransactions.sort(Comparator.comparing(LoanTransaction::getId));
        final LoanTransaction lastDisbursalTransaction = loanTransactions.getLast();
        final LocalDate lastTransactionDate = lastDisbursalTransaction.getTransactionDate();

        loanTransactions = loanTransactionRepository.findNonReversedMonetaryTransactionsByLoan(loan);
        Collections.reverse(loanTransactions);
        for (final LoanTransaction previousTransaction : loanTransactions) {
            if (DateUtils.isBefore(lastTransactionDate, previousTransaction.getTransactionDate())
                    && (previousTransaction.isRepaymentLikeType() || previousTransaction.isWaiver()
                            || previousTransaction.isChargePayment())) {
                throw new UndoLastTrancheDisbursementException(previousTransaction.getId());
            }
            if (previousTransaction.getId().compareTo(lastDisbursalTransaction.getId()) < 0) {
                break;
            }
        }
        final LoanDisbursementDetails disbursementDetail = loan.getDisbursementDetails(lastTransactionDate,
                lastDisbursalTransaction.getAmount());
        loanBalanceService.updateLoanToLastDisbursalState(loan, disbursementDetail);
        loan.getLoanTermVariations()
                .removeIf(loanTermVariations -> (loanTermVariations.getTermType().isDueDateVariation()
                        && DateUtils.isAfter(loanTermVariations.fetchDateValue(), lastTransactionDate))
                        || (loanTermVariations.getTermType().isEMIAmountVariation()
                                && DateUtils.isEqual(loanTermVariations.getTermApplicableFrom(), lastTransactionDate))
                        || DateUtils.isAfter(loanTermVariations.getTermApplicableFrom(), lastTransactionDate));
        reverseExistingTransactionsTillLastDisbursal(loan, lastDisbursalTransaction);
        loanScheduleService.regenerateScheduleWithReprocessingTransactions(loan, scheduleGeneratorDTO);
        actualChanges.put("undolastdisbursal", "true");
        actualChanges.put("disbursedAmount", loan.getDisbursedAmount());
        loanLifecycleStateMachine.determineAndTransition(loan, loan.getLastUserTransactionDate());

        return actualChanges;
    }

    private void waiveInterest(final Loan loan, final LoanTransaction waiveInterestTransaction,
            final ScheduleGeneratorDTO scheduleGeneratorDTO) {
        loanDownPaymentHandlerService.handleRepaymentOrRecoveryOrWaiverTransaction(loan, waiveInterestTransaction, null,
                scheduleGeneratorDTO);
    }

    private void undoWrittenOff(final Loan loan) {
        final LoanTransaction writeOffTransaction = loan.findWriteOffTransaction();
        loanChargeValidator.validateRepaymentTypeTransactionNotBeforeAChargeRefund(writeOffTransaction.getLoan(), writeOffTransaction,
                "reversed");
        writeOffTransaction.reverse();
        loanLifecycleStateMachine.transition(LoanEvent.WRITE_OFF_OUTSTANDING_UNDO, loan);
        if (loan.isProgressiveSchedule()) {
            final ScheduleGeneratorDTO scheduleGeneratorDTO = loanUtilService.buildScheduleGeneratorDTO(loan, null);
            loanScheduleService.regenerateRepaymentSchedule(loan, scheduleGeneratorDTO);
        }
        reprocessLoanTransactionsService.reprocessTransactions(loan);
    }

    /**
     * Reverse only disbursement, accruals, and repayments at disbursal transactions
     */
    public void reverseExistingTransactionsTillLastDisbursal(Loan loan, final LoanTransaction lastDisbursalTransaction) {
        LoanCharge chargeToDeactivate = null;

        for (final LoanCharge charge : loan.getCharges()) {
            if (charge.isTrancheDisbursementCharge()) {
                if (charge.getTrancheDisbursementCharge() != null
                        && charge.getTrancheDisbursementCharge().getloanDisbursementDetails() != null) {

                    LocalDate expectedDate = charge.getTrancheDisbursementCharge().getloanDisbursementDetails().expectedDisbursementDate();
                    LocalDate actualDate = charge.getTrancheDisbursementCharge().getloanDisbursementDetails().actualDisbursementDate();

                    if ((actualDate != null && actualDate.equals(lastDisbursalTransaction.getTransactionDate()))
                            || (expectedDate != null && expectedDate.equals(lastDisbursalTransaction.getTransactionDate()))) {
                        chargeToDeactivate = charge;
                        break;
                    }
                }
            }
        }

        if (chargeToDeactivate != null) {
            chargeToDeactivate.resetPaidAmount(loan.getCurrency());
            chargeToDeactivate.setActive(false);
        }

        // Now reverse all relevant transactions
        for (final LoanTransaction transaction : loan.getLoanTransactions()) {
            if (!DateUtils.isBefore(transaction.getTransactionDate(), lastDisbursalTransaction.getTransactionDate())
                    && transaction.getId().compareTo(lastDisbursalTransaction.getId()) >= 0
                    && (LoanDisbursalReversalContext.current() != null ? LoanDisbursalReversalContext.current().selects(transaction.getId())
                            : transaction.isAllowTypeTransactionAtTheTimeOfLastUndo())) {
                loanChargeValidator.validateRepaymentTypeTransactionNotBeforeAChargeRefund(transaction.getLoan(), transaction, "reversed");
                transaction.reverse();
                journalEntryPoster.postJournalEntriesForLoanTransaction(transaction, false, false);
            }
        }

        loanBalanceService.updateLoanSummaryDerivedFields(loan);

        if (loan.isAutoRepaymentForDownPaymentEnabled()) {
            // identify down-payment amount for the transaction
            BigDecimal disbursedAmountPercentageForDownPayment = loan.getLoanRepaymentScheduleDetail()
                    .getDisbursedAmountPercentageForDownPayment();
            Money downPaymentMoney = Money.of(loan.getCurrency(),
                    MathUtil.percentageOf(lastDisbursalTransaction.getAmount(), disbursedAmountPercentageForDownPayment, 19));

            // find the latest matching down-payment transaction based on date, amount and transaction type
            Optional<LoanTransaction> downPaymentTransaction = loan.getLoanTransactions().stream()
                    .filter(tr -> tr.getTransactionDate().equals(lastDisbursalTransaction.getTransactionDate())
                            && tr.getTypeOf().isDownPayment() && tr.getAmount().compareTo(downPaymentMoney.getAmount()) == 0)
                    .max(Comparator.comparing(LoanTransaction::getId));

            // reverse the down-payment transaction
            downPaymentTransaction.ifPresent(transaction -> {
                loanChargeValidator.validateRepaymentTypeTransactionNotBeforeAChargeRefund(transaction.getLoan(), transaction, "reversed");
                transaction.reverse();
                journalEntryPoster.postJournalEntriesForLoanTransaction(transaction, false, false);
            });
        }
    }

    public void closeAsMarkedForReschedule(final Loan loan, final JsonCommand command, final Map<String, Object> changes) {
        final LocalDate rescheduledOn = command.localDateValueOfParameterNamed(TRANSACTION_DATE);

        loan.setClosedOnDate(rescheduledOn);
        final LoanStatus statusEnum = loanLifecycleStateMachine.dryTransition(LoanEvent.LOAN_RESCHEDULE, loan);
        if (!statusEnum.hasStateOf(loan.getStatus())) {
            loanLifecycleStateMachine.transition(LoanEvent.LOAN_RESCHEDULE, loan);
            changes.put(PARAM_STATUS, LoanEnumerations.status(loan.getLoanStatus()));
        }

        loan.setRescheduledOnDate(rescheduledOn);
        changes.put(CLOSED_ON_DATE, command.stringValueOfParameterNamed(TRANSACTION_DATE));
        changes.put("rescheduledOnDate", command.stringValueOfParameterNamed(TRANSACTION_DATE));

        loanTransactionValidator.validateLoanRescheduleDate(loan);
    }

    private boolean canDisburse(final Loan loan) {
        final LoanStatus statusEnum = this.loanLifecycleStateMachine.dryTransition(LoanEvent.LOAN_DISBURSED, loan);

        boolean isMultiTrancheDisburse = false;
        LoanStatus actualLoanStatus = loan.getStatus();
        if ((actualLoanStatus.isActive() || actualLoanStatus.isClosedObligationsMet() || actualLoanStatus.isOverpaid())
                && loan.isAllTranchesNotDisbursed()) {
            isMultiTrancheDisburse = true;
        }
        return !statusEnum.hasStateOf(actualLoanStatus) || isMultiTrancheDisburse;
    }

    private void updateLoanRepaymentScheduleDates(final Loan loan, final LocalDate meetingStartDate, final String recuringRule,
            final boolean isHolidayEnabled, final List<Holiday> holidays, final WorkingDays workingDays,
            final boolean isSkipRepaymentonfirstdayofmonth, final Integer numberofDays) {
        // first repayment's from date is same as disbursement date.
        LocalDate tmpFromDate = loan.getDisbursementDate();
        final PeriodFrequencyType repaymentPeriodFrequencyType = loan.getLoanRepaymentScheduleDetail().getRepaymentPeriodFrequencyType();
        final Integer loanRepaymentInterval = loan.getLoanRepaymentScheduleDetail().getRepayEvery();
        final String frequency = CalendarUtils.getMeetingFrequencyFromPeriodFrequencyType(repaymentPeriodFrequencyType);

        LocalDate newRepaymentDate;
        LocalDate latestRepaymentDate = null;
        List<LoanRepaymentScheduleInstallment> installments = loan.getRepaymentScheduleInstallments();
        for (final LoanRepaymentScheduleInstallment loanRepaymentScheduleInstallment : installments) {
            LocalDate oldDueDate = loanRepaymentScheduleInstallment.getDueDate();

            // FIXME: AA this won't update repayment dates before current date.
            if (DateUtils.isAfter(oldDueDate, meetingStartDate) && DateUtils.isDateInTheFuture(oldDueDate)) {
                newRepaymentDate = CalendarUtils.getNewRepaymentMeetingDate(recuringRule, meetingStartDate, oldDueDate,
                        loanRepaymentInterval, frequency, workingDays, isSkipRepaymentonfirstdayofmonth, numberofDays);

                final LocalDate maxDateLimitForNewRepayment = getMaxDateLimitForNewRepayment(repaymentPeriodFrequencyType,
                        loanRepaymentInterval, tmpFromDate);

                if (DateUtils.isAfter(newRepaymentDate, maxDateLimitForNewRepayment)) {
                    newRepaymentDate = CalendarUtils.getNextRepaymentMeetingDate(recuringRule, meetingStartDate, tmpFromDate,
                            loanRepaymentInterval, frequency, workingDays, isSkipRepaymentonfirstdayofmonth, numberofDays);
                }

                if (isHolidayEnabled) {
                    newRepaymentDate = HolidayUtil.getRepaymentRescheduleDateToIfHoliday(newRepaymentDate, holidays);
                }
                if (DateUtils.isBefore(latestRepaymentDate, newRepaymentDate)) {
                    latestRepaymentDate = newRepaymentDate;
                }

                loanRepaymentScheduleInstallment.updateDueDate(newRepaymentDate);
                // reset from date to get actual daysInPeriod
                loanRepaymentScheduleInstallment.updateFromDate(tmpFromDate);
                tmpFromDate = newRepaymentDate;// update with new repayment date
            } else {
                tmpFromDate = oldDueDate;
            }
        }
        if (latestRepaymentDate != null) {
            loan.setExpectedMaturityDate(latestRepaymentDate);
        }
    }

    private LocalDate getMaxDateLimitForNewRepayment(final PeriodFrequencyType periodFrequencyType, final Integer loanRepaymentInterval,
            final LocalDate startDate) {
        LocalDate dueRepaymentPeriodDate = startDate;
        final int repaidEvery = 2 * loanRepaymentInterval;
        switch (periodFrequencyType) {
            case DAYS -> dueRepaymentPeriodDate = startDate.plusDays(repaidEvery);
            case WEEKS -> dueRepaymentPeriodDate = startDate.plusWeeks(repaidEvery);
            case MONTHS -> dueRepaymentPeriodDate = startDate.plusMonths(repaidEvery);
            case YEARS -> dueRepaymentPeriodDate = startDate.plusYears(repaidEvery);
            case INVALID, WHOLE_TERM -> {
            }
        }
        return dueRepaymentPeriodDate.minusDays(1);// get 2n-1 range date from startDate
    }

    private void updateLoanRepaymentScheduleDates(final Loan loan, final String recurringRule, final boolean isHolidayEnabled,
            final List<Holiday> holidays, final WorkingDays workingDays, final LocalDate presentMeetingDate, final LocalDate newMeetingDate,
            final boolean isSkipRepaymentOnFirstDayOfMonth, final Integer numberOfDays) {
        // first repayment's from date is same as disbursement date.
        // meetingStartDate is used as seedDate Capture the seedDate from user and use the seedDate as meetingStart date

        LocalDate tmpFromDate = loan.getDisbursementDate();
        final PeriodFrequencyType repaymentPeriodFrequencyType = loan.getLoanRepaymentScheduleDetail().getRepaymentPeriodFrequencyType();
        final Integer loanRepaymentInterval = loan.getLoanRepaymentScheduleDetail().getRepayEvery();
        final String frequency = CalendarUtils.getMeetingFrequencyFromPeriodFrequencyType(repaymentPeriodFrequencyType);

        LocalDate newRepaymentDate;
        boolean isFirstTime = true;
        LocalDate latestRepaymentDate = null;
        List<LoanRepaymentScheduleInstallment> installments = loan.getRepaymentScheduleInstallments();
        for (final LoanRepaymentScheduleInstallment loanRepaymentScheduleInstallment : installments) {
            LocalDate oldDueDate = loanRepaymentScheduleInstallment.getDueDate();
            if (!DateUtils.isBefore(oldDueDate, presentMeetingDate)) {
                if (isFirstTime) {
                    isFirstTime = false;
                    newRepaymentDate = newMeetingDate;
                } else {
                    // tmpFromDate.plusDays(1) is done to make sure
                    // getNewRepaymentMeetingDate method returns next meeting
                    // date and not the same as tmpFromDate
                    newRepaymentDate = CalendarUtils.getNewRepaymentMeetingDate(recurringRule, tmpFromDate, tmpFromDate.plusDays(1),
                            loanRepaymentInterval, frequency, workingDays, isSkipRepaymentOnFirstDayOfMonth, numberOfDays);
                }

                if (isHolidayEnabled) {
                    newRepaymentDate = HolidayUtil.getRepaymentRescheduleDateToIfHoliday(newRepaymentDate, holidays);
                }
                if (DateUtils.isBefore(latestRepaymentDate, newRepaymentDate)) {
                    latestRepaymentDate = newRepaymentDate;
                }
                loanRepaymentScheduleInstallment.updateDueDate(newRepaymentDate);
                // reset from date to get actual daysInPeriod

                loanRepaymentScheduleInstallment.updateFromDate(tmpFromDate);

                tmpFromDate = newRepaymentDate;// update with new repayment date
            } else {
                tmpFromDate = oldDueDate;
            }
        }
        if (latestRepaymentDate != null) {
            loan.setExpectedMaturityDate(latestRepaymentDate);
        }
    }

    @Override
    @Transactional
    public CommandProcessingResult updateLoanSimulation(final JsonCommand command) {
        final Long loanId = command.getLoanId();
        final Loan loan = this.loanRepositoryWrapper.findOneWithNotFoundDetection(loanId, true);

        final Map<String, Object> changes = new HashMap<>();

        final Boolean isSimulation = command.booleanObjectValueOfParameterNamed("isSimulation");
        final LocalDate simulatedDate = command.localDateValueOfParameterNamed("simulatedDate");

        // Validate simulation fields
        this.loanSimulationValidator.validateSimulationFields(loanId, isSimulation, simulatedDate);

        // When enabling simulation for the first time, store baseline
        if (Boolean.TRUE.equals(isSimulation) && loan.getSimulationStartLastClosedBusinessDate() == null) {
            final LocalDate baselineDate = loan.getLastClosedBusinessDate() != null ? loan.getLastClosedBusinessDate()
                    : loan.getActualDisbursementDate();
            loan.setSimulationStartLastClosedBusinessDate(baselineDate);
            changes.put("simulationStartLastClosedBusinessDate", baselineDate);
        }

        // Update isSimulation
        if (command.isChangeInBooleanParameterNamed("isSimulation", loan.getIsSimulation())) {
            loan.setIsSimulation(isSimulation);
            changes.put("isSimulation", isSimulation);
        }

        // Update simulatedDate
        if (simulatedDate != null && !simulatedDate.equals(loan.getSimulatedDate())) {
            loan.validateSimulatedDate(simulatedDate);
            loan.setSimulatedDate(simulatedDate);
            changes.put("simulatedDate", simulatedDate);
        }

        // When disabling simulation, clear fields
        if (Boolean.FALSE.equals(isSimulation)) {
            loan.setSimulatedDate(null);
            loan.setSimulationStartLastClosedBusinessDate(null);
            changes.put("simulatedDate", null);
            changes.put("simulationStartLastClosedBusinessDate", null);
        }

        if (!changes.isEmpty()) {
            this.loanRepositoryWrapper.saveAndFlush(loan);
        }

        return new CommandProcessingResultBuilder() //
                .withCommandId(command.commandId()) //
                .withEntityId(loanId) //
                .withEntityExternalId(loan.getExternalId()) //
                .withOfficeId(loan.getOfficeId()) //
                .withClientId(loan.getClientId()) //
                .withGroupId(loan.getGroupId()) //
                .withLoanId(loan.getId()) //
                .with(changes) //
                .build();
    }

    @Override
    public void setLoanDimensions(final Long loanId, final String dimensions) {
        final Loan loan = this.loanRepositoryWrapper.findOneWithNotFoundDetection(loanId, true);
        loan.setDimensions(dimensions);
        this.loanRepositoryWrapper.saveAndFlush(loan);
    }

    static void validateConfiguredDisbursalMethod(Loan loan, PaymentDetail paymentDetail) {
        var configuredDisbursalMethod = loan.getDisbursalMethodPaymentType();
        if (configuredDisbursalMethod == null || paymentDetail == null || paymentDetail.getPaymentType() == null
                || !configuredDisbursalMethod.getId().equals(paymentDetail.getPaymentType().getId())) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.disbursal.configured.payment.required",
                    "Use the loan configured disbursal payment method; review the loan configuration before disbursement");
        }
    }

    private PaymentDetail disbursalPaymentDetail(Loan loan, JsonCommand command, Map<String, Object> changes, boolean transfer) {
        PaymentDetail detail = paymentDetailWritePlatformService.createAndPersistPaymentDetail(command, changes);
        if (detail != null || PaymentDefaultsContext.isSuppressed()) return detail;
        if (transfer) return paymentDetailWritePlatformService.defaultPaymentDetail("INTERNAL_TRANSFER");
        var method = loan.getDisbursalMethodPaymentType();
        if (method == null) {
            throw new GeneralPlatformDomainRuleException("error.msg.loan.disbursal.configured.payment.required",
                    "Configure the loan disbursal payment method before disbursement");
        }
        changes.put("paymentTypeId", method.getId());
        return paymentDetailWritePlatformService.persistPaymentDetail(PaymentDetail.generatePaymentDetail(method, command, changes));
    }
}
