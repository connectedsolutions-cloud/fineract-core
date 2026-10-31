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
package org.apache.fineract.portfolio.namingsequence.service;

import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.domain.ExternalId;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.namingsequence.CredesalNamingCodes;
import org.apache.fineract.portfolio.namingsequence.CredesalNamingNamespace;
import org.apache.fineract.portfolio.namingsequence.domain.CredesalNamingReservation;
import org.apache.fineract.portfolio.namingsequence.domain.CredesalNamingReservationRepository;
import org.apache.fineract.portfolio.namingsequence.domain.CredesalNamingSequence;
import org.apache.fineract.portfolio.namingsequence.domain.CredesalNamingSequenceRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CredesalNamingSequenceServiceImpl implements CredesalNamingSequenceService {

    private static final String PARTY_COLLISION_SQL = """
            select count(1) from m_client
             where external_id ~ '^[0-9]{10}$'
               and right(external_id, 5) = ?
            """;
    private static final String NAMING_LOCK_SQL = "select pg_advisory_xact_lock(hashtextextended(?, 0))";

    private final CredesalNamingSequenceRepository sequenceRepository;
    private final CredesalNamingReservationRepository reservationRepository;
    private final JdbcTemplate jdbcTemplate;

    @Override
    @Transactional
    public Optional<String> allocateLoanAccountNo(final Client client, final String numberingCode, final String reservationKey) {
        return allocateIfEligible(CredesalNamingNamespace.LOAN, client, numberingCode, reservationKey);
    }

    @Override
    @Transactional
    public Optional<String> allocateSavingsAccountNo(final Client client, final String numberingCode, final String reservationKey) {
        return allocateIfEligible(CredesalNamingNamespace.SAVINGS, client, numberingCode, reservationKey);
    }

    @Override
    @Transactional
    public String allocateShareCertificateNumber(final Client client, final String numberingCode, final String reservationKey) {
        return allocateIfEligible(CredesalNamingNamespace.SHARE_CERTIFICATE, client, numberingCode, reservationKey)
                .orElseThrow(() -> new GeneralPlatformDomainRuleException("error.msg.credesal.naming.certificate.ineligible",
                        "Cannot allocate a share certificate number without a valid affiliation prefix and numbering code."));
    }

    @Override
    @Transactional
    public String allocateProvisionalShareCertificateNumber(final String reservationKey) {
        return allocate(CredesalNamingNamespace.SHARE_CERTIFICATE_PROVISIONAL, "CP", reservationKey);
    }

    @Override
    @Transactional
    public ShareSerialAllocation allocateShareSerialRange(final String shareClass, final int quantity, final String reservationKey) {
        final String prefix = shareSerialPrefix(shareClass);
        if (StringUtils.isNotBlank(reservationKey)) {
            lockAllocation(CredesalNamingNamespace.SHARE_SERIAL, "reservation", reservationKey);
            final Optional<CredesalNamingReservation> existing = reservationRepository
                    .findByNamespaceAndReservationKey(CredesalNamingNamespace.SHARE_SERIAL.name(), reservationKey);
            if (existing.isPresent()) {
                return ShareSerialAllocation.parse(existing.get().getAllocatedValue());
            }
        }
        if (quantity < 1) {
            throw new GeneralPlatformDomainRuleException("error.msg.credesal.naming.share.serial.quantity",
                    "Share serial allocation requires a positive quantity.");
        }
        lockAllocation(CredesalNamingNamespace.SHARE_SERIAL, "sequence", prefix);
        final CredesalNamingSequence sequence = lockOrCreate(CredesalNamingNamespace.SHARE_SERIAL, prefix);
        long start = sequence.getLastOrdinal().longValue() + 1L;
        long end = sequence.getLastOrdinal().longValue() + quantity;
        final Long occupiedEnd = jdbcTemplate.queryForObject("""
                select coalesce(max(share_serial_end), 0) from credesal_share_certificate
                 where share_class_code = ? and share_serial_end >= ?
                """, Long.class, shareClass, start);
        if (occupiedEnd != null && occupiedEnd >= start) {
            start = occupiedEnd + 1L;
            end = occupiedEnd + quantity;
        }
        if (end > Integer.MAX_VALUE) {
            throw new GeneralPlatformDomainRuleException("error.msg.credesal.naming.exhausted",
                    "Share serial sequence exhausted for " + prefix + ".");
        }
        sequence.setLastOrdinal((int) end);
        sequenceRepository.save(sequence);
        final ShareSerialAllocation allocation = new ShareSerialAllocation(start, end);
        if (StringUtils.isNotBlank(reservationKey)) {
            reservationRepository.save(CredesalNamingReservation.create(CredesalNamingNamespace.SHARE_SERIAL.name(), reservationKey,
                    allocation.reservationValue()));
        }
        return allocation;
    }

    @Override
    @Transactional
    public String allocateVistaPassbookNumber(final String reservationKey) {
        return allocate(CredesalNamingNamespace.VISTA_PASSBOOK, "", reservationKey);
    }

    private static String shareSerialPrefix(final String shareClass) {
        return switch (shareClass) {
            case "1AC" -> "COMMON";
            case "1AP" -> "PREFERRED";
            default -> throw new GeneralPlatformDomainRuleException("error.msg.credesal.naming.share.serial.class",
                    "Share serials require numbering code 1AC or 1AP.");
        };
    }

    private Optional<String> allocateIfEligible(final CredesalNamingNamespace namespace, final Client client, final String numberingCode,
            final String reservationKey) {
        final String normalized = CredesalNamingCodes.normalize(numberingCode);
        if (normalized == null || !CredesalNamingCodes.isValid(namespace, normalized)) {
            return Optional.empty();
        }
        final Optional<String> partyPrefix = resolvePartyPrefix(client);
        if (partyPrefix.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(allocate(namespace, CredesalNamingCodes.composePrefix(partyPrefix.get(), normalized), reservationKey));
    }

    private Optional<String> resolvePartyPrefix(final Client client) {
        if (client == null) {
            return Optional.empty();
        }
        final ExternalId externalId = client.getExternalId();
        if (externalId == null || externalId.isEmpty()) {
            return Optional.empty();
        }
        final Optional<String> partyPrefix = CredesalNamingCodes.extractPartyPrefix(externalId.getValue());
        if (partyPrefix.isEmpty()) {
            return Optional.empty();
        }
        final Integer matchingClients = jdbcTemplate.queryForObject(PARTY_COLLISION_SQL, Integer.class, partyPrefix.get());
        if (matchingClients != null && matchingClients > 1) {
            return Optional.empty();
        }
        return partyPrefix;
    }

    private String allocate(final CredesalNamingNamespace namespace, final String prefix, final String reservationKey) {
        if (StringUtils.isNotBlank(reservationKey)) {
            lockAllocation(namespace, "reservation", reservationKey);
            final Optional<CredesalNamingReservation> existing = reservationRepository.findByNamespaceAndReservationKey(namespace.name(),
                    reservationKey);
            if (existing.isPresent()) {
                return existing.get().getAllocatedValue();
            }
        }

        lockAllocation(namespace, "sequence", prefix);
        final CredesalNamingSequence sequence = lockOrCreate(namespace, prefix);
        int next = sequence.getLastOrdinal() + 1;
        while (next <= namespace.getMaxOrdinal()) {
            final String candidate = CredesalNamingCodes.formatValue(prefix, next, namespace.getOrdinalWidth());
            if (!valueExists(namespace, candidate)) {
                sequence.setLastOrdinal(next);
                sequenceRepository.save(sequence);
                if (StringUtils.isNotBlank(reservationKey)) {
                    reservationRepository.save(CredesalNamingReservation.create(namespace.name(), reservationKey, candidate));
                }
                return candidate;
            }
            next++;
        }
        throw new GeneralPlatformDomainRuleException("error.msg.credesal.naming.exhausted",
                "Naming sequence exhausted for " + namespace + " prefix " + prefix + ".");
    }

    private void lockAllocation(final CredesalNamingNamespace namespace, final String kind, final String value) {
        // Transaction-scoped PostgreSQL locks serialize the first insert as well as later row updates.
        jdbcTemplate.query(NAMING_LOCK_SQL, rs -> null, "credesal:naming:" + namespace.name() + ":" + kind + ":" + value);
    }

    private CredesalNamingSequence lockOrCreate(final CredesalNamingNamespace namespace, final String prefix) {
        final Optional<CredesalNamingSequence> existing = sequenceRepository.findByNamespaceAndPrefixForUpdate(namespace.name(), prefix);
        if (existing.isPresent()) {
            return existing.get();
        }
        if (namespace == CredesalNamingNamespace.SHARE_CERTIFICATE_PROVISIONAL || namespace == CredesalNamingNamespace.SHARE_SERIAL) {
            throw new GeneralPlatformDomainRuleException("error.msg.credesal.naming.seed.missing",
                    "Naming sequence " + namespace + " prefix " + prefix + " has not been seeded.");
        }
        final int seed = namespace == CredesalNamingNamespace.SHARE_CERTIFICATE ? 0 : seedOrdinal(namespace, prefix);
        return sequenceRepository.saveAndFlush(CredesalNamingSequence.create(namespace.name(), prefix, seed));
    }

    private int seedOrdinal(final CredesalNamingNamespace namespace, final String prefix) {
        final String sql = existingValuesSql(namespace);
        if (sql == null) {
            return 0;
        }
        final int expectedLength = prefix.length() + namespace.getOrdinalWidth();
        final List<String> values = jdbcTemplate.queryForList(sql, String.class, prefix + "%", expectedLength);
        int max = 0;
        for (final String value : values) {
            final Optional<Integer> ordinal = CredesalNamingCodes.parseOrdinal(value, prefix, namespace.getOrdinalWidth());
            if (ordinal.isPresent() && ordinal.get() > max) {
                max = ordinal.get();
            }
        }
        return max;
    }

    private boolean valueExists(final CredesalNamingNamespace namespace, final String value) {
        final String sql = uniquenessSql(namespace);
        if (sql == null) {
            return false;
        }
        final Integer count = jdbcTemplate.queryForObject(sql, Integer.class, value);
        return count != null && count > 0;
    }

    private static String existingValuesSql(final CredesalNamingNamespace namespace) {
        return switch (namespace) {
            case LOAN -> "select account_no from m_loan where account_no like ? and length(account_no) = ?";
            case SAVINGS -> "select account_no from m_savings_account where account_no like ? and length(account_no) = ?";
            case SHARE_CERTIFICATE, SHARE_CERTIFICATE_PROVISIONAL, SHARE_SERIAL, VISTA_PASSBOOK -> null;
        };
    }

    private static String uniquenessSql(final CredesalNamingNamespace namespace) {
        return switch (namespace) {
            case LOAN -> "select count(1) from m_loan where account_no = ?";
            case SAVINGS -> "select count(1) from m_savings_account where account_no = ?";
            case SHARE_CERTIFICATE -> "select count(1) from credesal_share_certificate where certificate_number = ?";
            case SHARE_CERTIFICATE_PROVISIONAL -> "select count(1) from credesal_share_certificate where provisional_number = ?";
            case SHARE_SERIAL -> null;
            case VISTA_PASSBOOK -> "select count(1) from credesal_savings_passbook where passbook_number = ?";
        };
    }
}
