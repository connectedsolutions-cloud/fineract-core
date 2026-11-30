package org.apache.fineract.portfolio.savings.passbook.handler;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.annotation.CommandType;
import org.apache.fineract.commands.handler.NewCommandSourceHandler;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.portfolio.savings.passbook.service.SavingsPassbookWritePlatformService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

public final class SavingsPassbookCommandHandlers {

    private SavingsPassbookCommandHandlers() {}

    @Service
    @RequiredArgsConstructor
    @CommandType(entity = "SAVINGSPASSBOOK", action = "IMPORT")
    static class Import implements NewCommandSourceHandler {

        private final SavingsPassbookWritePlatformService service;

        @Transactional
        @Override
        public CommandProcessingResult processCommand(final JsonCommand command) {
            return this.service.importPassbook(command);
        }
    }

    @Service
    @RequiredArgsConstructor
    @CommandType(entity = "SAVINGSPASSBOOK", action = "ISSUE")
    static class Issue implements NewCommandSourceHandler {

        private final SavingsPassbookWritePlatformService service;

        @Transactional
        @Override
        public CommandProcessingResult processCommand(final JsonCommand command) {
            return this.service.issue(command);
        }
    }

    @Service
    @RequiredArgsConstructor
    @CommandType(entity = "SAVINGSPASSBOOK", action = "REPLACE")
    static class Replace implements NewCommandSourceHandler {

        private final SavingsPassbookWritePlatformService service;

        @Transactional
        @Override
        public CommandProcessingResult processCommand(final JsonCommand command) {
            return this.service.replace(command);
        }
    }

    @Service
    @RequiredArgsConstructor
    @CommandType(entity = "SAVINGSPASSBOOK", action = "MARKFULL")
    static class MarkFull implements NewCommandSourceHandler {

        private final SavingsPassbookWritePlatformService service;

        @Transactional
        @Override
        public CommandProcessingResult processCommand(final JsonCommand command) {
            return this.service.markFull(command);
        }
    }

    @Service
    @RequiredArgsConstructor
    @CommandType(entity = "SAVINGSPASSBOOK", action = "DEACTIVATE")
    static class Deactivate implements NewCommandSourceHandler {

        private final SavingsPassbookWritePlatformService service;

        @Transactional
        @Override
        public CommandProcessingResult processCommand(final JsonCommand command) {
            return this.service.deactivate(command);
        }
    }

    @Service
    @RequiredArgsConstructor
    @CommandType(entity = "SAVINGSPASSBOOK", action = "CORRECTCURSOR")
    static class CorrectCursor implements NewCommandSourceHandler {

        private final SavingsPassbookWritePlatformService service;

        @Transactional
        @Override
        public CommandProcessingResult processCommand(final JsonCommand command) {
            return this.service.correctCursor(command);
        }
    }

    @Service
    @RequiredArgsConstructor
    @CommandType(entity = "SAVINGSPASSBOOK", action = "PRINT")
    static class Print implements NewCommandSourceHandler {

        private final SavingsPassbookWritePlatformService service;

        @Transactional
        @Override
        public CommandProcessingResult processCommand(final JsonCommand command) {
            return this.service.commitPrint(command);
        }
    }
}
