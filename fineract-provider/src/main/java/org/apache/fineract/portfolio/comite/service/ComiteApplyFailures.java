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
package org.apache.fineract.portfolio.comite.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;

/**
 * Staff-facing reasons for a comité otorgamiento apply that cannot be completed.
 */
public final class ComiteApplyFailures {

    public static final String DISBURSEMENT_BEFORE_APPROVAL = "error.msg.sesion.comite.apply.disbursement.before.approval";
    public static final String LOAN_FAILED = "error.msg.sesion.comite.apply.loan.failed";
    public static final String ALREADY_APPROVED = "error.msg.sesion.comite.apply.loan.already.approved";
    public static final String NOT_WAITING = "error.msg.sesion.comite.apply.loan.not.waiting";
    public static final String BEFORE_OFFICE_JOINING = "error.msg.sesion.comite.apply.loan.before.office.joining";
    public static final String APPROVAL_AFTER_BUSINESS_DATE = "error.msg.sesion.comite.apply.approval.after.business.date";
    public static final String AMOUNT_ABOVE_REQUESTED = "error.msg.sesion.comite.apply.loan.amount.above.requested";
    public static final String AMOUNT_ABOVE_MAXIMUM = "error.msg.sesion.comite.apply.loan.amount.above.maximum";
    public static final String DISBURSAL_METHOD_MISSING = "error.msg.sesion.comite.apply.loan.disbursal.method.missing";
    public static final String LOAN_MISSING = "error.msg.sesion.comite.apply.loan.missing";
    public static final String PROCESSING_FAILED = "error.msg.sesion.comite.apply.loan.processing.failed";
    public static final String ACCOUNTING_CUTOFF = "error.msg.sesion.comite.apply.loan.accounting.cutoff";
    public static final String NOTHING_SAVED = "error.msg.sesion.comite.apply.nothing.saved";

    private static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    static final String NOTHING_SAVED_MESSAGE = "Nothing in this session was saved. Fix the loans above and apply approvals again.";

    private ComiteApplyFailures() {}

    public static ApiParameterError disbursementBeforeApproval(final String accountNumber, final Long loanId,
            final LocalDate expectedDisbursementDate, final LocalDate approvalDate) {
        final String label = label(accountNumber, loanId);
        final String message = "Loan " + label + " was not approved because its expected disbursement date (" + expectedDisbursementDate
                + ") is before the approval date (" + approvalDate + "). Change the expected disbursement date to " + approvalDate
                + " or a later date, then apply approvals again.";
        return ApiParameterError.generalError(DISBURSEMENT_BEFORE_APPROVAL, message, label, expectedDisbursementDate, approvalDate);
    }

    public static ApiParameterError alreadyApproved(final String accountNumber, final Long loanId) {
        final String label = label(accountNumber, loanId);
        final String message = "Loan " + label + " is already approved. Remove it from this session, then apply approvals again.";
        return ApiParameterError.generalError(ALREADY_APPROVED, message, label);
    }

    public static ApiParameterError notWaitingForApproval(final String accountNumber, final Long loanId, final LoanStatus status) {
        final String label = label(accountNumber, loanId);
        final String statusCode = status == null ? "loanStatusType.invalid" : status.getCode();
        final String statusLabel = statusLabel(status);
        final String message = "Loan " + label + " cannot be approved because it is " + statusLabel
                + ". This committee can approve only a loan that is still waiting for approval. Remove it from the session, then apply approvals again.";
        return ApiParameterError.generalError(NOT_WAITING, message, label, statusCode, statusLabel);
    }

    public static ApiParameterError beforeOfficeJoining(final String accountNumber, final Long loanId, final LocalDate approvalDate,
            final LocalDate officeJoiningDate) {
        final String label = label(accountNumber, loanId);
        final String message = "Loan " + label + " cannot be approved on " + approvalDate + " because the client joined this office on "
                + officeJoiningDate + ". The approval date has to be on or after the day the client joined the office.";
        return ApiParameterError.generalError(BEFORE_OFFICE_JOINING, message, label, approvalDate, officeJoiningDate);
    }

    public static ApiParameterError approvalAfterBusinessDate(final LocalDate approvalDate, final LocalDate businessDate) {
        final String business = businessDate == null ? "the business date" : businessDate.toString();
        final String message = "This committee approves loans on today's date (" + approvalDate + "). That date is after " + business
                + ". Advance the business date to " + approvalDate + " or later, then apply approvals again.";
        return ApiParameterError.generalError(APPROVAL_AFTER_BUSINESS_DATE, message, approvalDate, businessDate);
    }

    public static ApiParameterError amountAboveRequested(final String accountNumber, final Long loanId, final Object requested,
            final Object approved) {
        final String label = label(accountNumber, loanId);
        final String message = "Loan " + label + " cannot be approved because the approved amount " + text(approved)
                + " is higher than the amount the client requested " + text(requested) + ".";
        return ApiParameterError.generalError(AMOUNT_ABOVE_REQUESTED, message, label, text(requested), text(approved));
    }

    public static ApiParameterError amountAboveMaximum(final String accountNumber, final Long loanId, final Object approved,
            final Object maximum) {
        final String label = label(accountNumber, loanId);
        final String message = "Loan " + label + " cannot be approved because the approved amount " + text(approved)
                + " is higher than the maximum this product allows " + text(maximum) + ".";
        return ApiParameterError.generalError(AMOUNT_ABOVE_MAXIMUM, message, label, text(approved), text(maximum));
    }

    public static ApiParameterError disbursalMethodMissing(final String accountNumber, final Long loanId) {
        final String label = label(accountNumber, loanId);
        return ApiParameterError.generalError(DISBURSAL_METHOD_MISSING,
                "Loan " + label + " has no saved disbursement method. Select a disbursement method in the loan application, save it, "
                        + "then apply approvals again.",
                label);
    }

    public static ApiParameterError loanMissing(final Long loanId) {
        final String label = label(null, loanId);
        final String message = "Loan " + label + " could not be found, so it cannot be approved in this session.";
        return ApiParameterError.generalError(LOAN_MISSING, message, label);
    }

    public static ApiParameterError fromApprovalFailure(final String accountNumber, final Long loanId, final LocalDate approvalDate,
            final Throwable cause) {
        final String code = globalisationCode(cause);
        final String text = reason(cause);
        if (code != null && code.contains("expecteddisbursal.should.be.on.or.after.approval.date")) {
            final LocalDate expected = dateArg(cause, 1);
            final LocalDate approvedOn = dateArg(cause, 0) != null ? dateArg(cause, 0) : approvalDate;
            if (expected != null && approvedOn != null) {
                return disbursementBeforeApproval(accountNumber, loanId, expected, approvedOn);
            }
        }
        if (code != null && code.contains("cannot.be.before.client.transfer.date")) {
            final LocalDate joining = dateArg(cause, 0);
            if (joining != null) {
                return beforeOfficeJoining(accountNumber, loanId, approvalDate, joining);
            }
        }
        if (code != null && code.contains("cannot.be.a.future.date")) {
            return approvalAfterBusinessDate(approvalDate, DateUtils.getBusinessLocalDate());
        }
        if (code != null && code.contains("amount.can't.be.greater.than.maximum")) {
            return amountAboveMaximum(accountNumber, loanId, arg(cause, 0), arg(cause, 1));
        }
        if (code != null && code.contains("amount.can't.be.greater.than.loan.amount.demanded")) {
            return amountAboveRequested(accountNumber, loanId, arg(cause, 0), arg(cause, 1));
        }
        if (text.toLowerCase().contains("already approved")) {
            return alreadyApproved(accountNumber, loanId);
        }
        if (code != null && code.contains("not.submitted.and.pending")) {
            return notWaitingForApproval(accountNumber, loanId, null);
        }
        return loanFailed(accountNumber, loanId, cause);
    }

    public static ApiParameterError loanFailed(final String accountNumber, final Long loanId, final Throwable cause) {
        final String label = label(accountNumber, loanId);
        final String reason = reason(cause);
        final String message = "Loan " + label + " was not approved. " + reason;
        return ApiParameterError.generalError(LOAN_FAILED, message, label, reason);
    }

    public static ApiParameterError processingFailed(final String accountNumber, final Long loanId, final Throwable cause) {
        final String label = label(accountNumber, loanId);
        final String code = globalisationCode(cause);
        if (code != null && code.startsWith("error.msg.accounting.cutoff")) {
            final String date = firstIsoDate(reason(cause));
            final String message = "Loan " + label + " could not be prepared for disbursement because accounting is closed for " + date
                    + ". This step posts the loan portfolio, cashier charges, and the amount payable for disbursement. Use a date accounting still accepts, then apply approvals again.";
            return ApiParameterError.generalError(ACCOUNTING_CUTOFF, message, label, date);
        }
        final String reason = reason(cause);
        final String message = "Loan " + label
                + " could not be prepared for disbursement. This step posts the loan portfolio, applies cashier charges, and records the amount to disburse. "
                + reason;
        return ApiParameterError.generalError(PROCESSING_FAILED, message, label, reason);
    }

    public static PlatformApiDataValidationException failed(final List<ApiParameterError> loanErrors) {
        final List<ApiParameterError> errors = new ArrayList<>(loanErrors);
        errors.add(ApiParameterError.generalError(NOTHING_SAVED, NOTHING_SAVED_MESSAGE));
        final String summary = errors.stream().map(ApiParameterError::getDefaultUserMessage).collect(Collectors.joining(" "));
        return new PlatformApiDataValidationException("error.msg.sesion.comite.apply.failed", summary, errors);
    }

    static String label(final String accountNumber, final Long loanId) {
        if (accountNumber != null && !accountNumber.isBlank()) {
            return accountNumber;
        }
        return loanId == null ? "unknown" : "#" + loanId;
    }

    static String reason(final Throwable cause) {
        String message = null;
        if (cause instanceof PlatformApiDataValidationException validation && validation.getErrors() != null
                && !validation.getErrors().isEmpty()) {
            message = validation.getErrors().stream().map(ApiParameterError::getDefaultUserMessage)
                    .filter(text -> text != null && !text.isBlank()).collect(Collectors.joining(" "));
        }
        if ((message == null || message.isBlank()) && cause instanceof AbstractPlatformException platform
                && platform.getDefaultUserMessage() != null && !platform.getDefaultUserMessage().isBlank()) {
            message = platform.getDefaultUserMessage().trim();
        } else if ((message == null || message.isBlank()) && cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()) {
            message = cause.getMessage().trim();
        }
        if (message == null) {
            message = "The server rejected the operation.";
        }
        if (message.length() > 500) {
            message = message.substring(0, 500) + "...";
        }
        if (!message.endsWith(".")) {
            message = message + ".";
        }
        return message;
    }

    static String statusLabel(final LoanStatus status) {
        if (status == null) {
            return "not waiting for approval";
        }
        return switch (status) {
            case APPROVED -> "approved";
            case ACTIVE -> "active";
            case REJECTED -> "rejected";
            case WITHDRAWN_BY_CLIENT -> "withdrawn by the client";
            case CLOSED_OBLIGATIONS_MET -> "closed";
            case CLOSED_WRITTEN_OFF -> "written off";
            case CLOSED_RESCHEDULE_OUTSTANDING_AMOUNT -> "closed by reschedule";
            case OVERPAID -> "overpaid";
            case TRANSFER_IN_PROGRESS -> "being transferred";
            case TRANSFER_ON_HOLD -> "on hold for transfer";
            case SUBMITTED_AND_PENDING_APPROVAL -> "waiting for approval";
            case INVALID -> "not waiting for approval";
        };
    }

    private static String globalisationCode(final Throwable cause) {
        Throwable current = cause;
        while (current != null) {
            if (current instanceof PlatformApiDataValidationException validation && validation.getErrors() != null) {
                for (ApiParameterError error : validation.getErrors()) {
                    if (error.getUserMessageGlobalisationCode() != null) {
                        return error.getUserMessageGlobalisationCode();
                    }
                }
            }
            if (current instanceof AbstractPlatformException platform && platform.getGlobalisationMessageCode() != null) {
                return platform.getGlobalisationMessageCode();
            }
            current = current.getCause();
        }
        return null;
    }

    private static Object arg(final Throwable cause, final int index) {
        final AbstractPlatformException platform = platformException(cause);
        if (platform == null || platform.getDefaultUserMessageArgs() == null || platform.getDefaultUserMessageArgs().length <= index) {
            return null;
        }
        return platform.getDefaultUserMessageArgs()[index];
    }

    private static LocalDate dateArg(final Throwable cause, final int index) {
        final Object value = arg(cause, index);
        if (value instanceof LocalDate date) {
            return date;
        }
        if (value instanceof String text) {
            try {
                return LocalDate.parse(text);
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    private static AbstractPlatformException platformException(final Throwable cause) {
        Throwable current = cause;
        while (current != null) {
            if (current instanceof AbstractPlatformException platform) {
                return platform;
            }
            current = current.getCause();
        }
        return null;
    }

    private static String firstIsoDate(final String text) {
        if (text == null) {
            return "that date";
        }
        final Matcher matcher = ISO_DATE.matcher(text);
        return matcher.find() ? matcher.group() : "that date";
    }

    private static String text(final Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
