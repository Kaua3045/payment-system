package com.payment.system.application.usecases.transactions.create;

import com.payment.system.application.exceptions.AccountIsNotActiveException;
import com.payment.system.application.exceptions.DuplicateIdempotencyKeyException;
import com.payment.system.application.exceptions.IdempotencyKeyReusedException;
import com.payment.system.application.exceptions.UseCaseInputCannotBeNullException;
import com.payment.system.application.gateways.AccountGateway;
import com.payment.system.application.gateways.FraudGateway;
import com.payment.system.application.gateways.PixKeyGateway;
import com.payment.system.application.repositories.LedgerRepository;
import com.payment.system.application.repositories.TransactionRepository;
import com.payment.system.application.wrapper.ApplicationLogger;
import com.payment.system.application.wrapper.Metrics;
import com.payment.system.application.wrapper.TracerWrapper;
import com.payment.system.application.wrapper.TransactionManager;
import com.payment.system.domain.accounts.AccountStatus;
import com.payment.system.domain.exceptions.*;
import com.payment.system.domain.frauds.ChannelDetails;
import com.payment.system.domain.frauds.RequestContext;
import com.payment.system.domain.frauds.Verdict;
import com.payment.system.domain.ledger.LedgerEntry;
import com.payment.system.domain.ledger.LedgerReservation;
import com.payment.system.domain.transactions.DepositSource;
import com.payment.system.domain.transactions.Transaction;
import com.payment.system.domain.transactions.TransactionType;
import com.payment.system.domain.valueobjects.Money;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class DefaultCreateTransactionUseCase extends CreateTransactionUseCase {

    private final AccountGateway accountGateway;
    private final PixKeyGateway pixKeyGateway;
    private final FraudGateway fraudGateway;

    private final TransactionRepository transactionRepository;
    private final LedgerRepository ledgerRepository;

    private final TransactionManager transactionManager;

    private final Metrics metrics;
    private final TracerWrapper trace;

    private final int reservationExpiresInMinutes;

    public DefaultCreateTransactionUseCase(
            final AccountGateway accountGateway,
            final PixKeyGateway pixKeyGateway,
            final FraudGateway fraudGateway,
            final TransactionRepository transactionRepository,
            final LedgerRepository ledgerRepository,
            final TransactionManager transactionManager,
            final Metrics metrics,
            final ApplicationLogger logger,
            final TracerWrapper trace,
            final int reservationExpiresInMinutes
    ) {
        super(logger);
        this.accountGateway = Objects.requireNonNull(accountGateway);
        this.pixKeyGateway = Objects.requireNonNull(pixKeyGateway);
        this.fraudGateway = Objects.requireNonNull(fraudGateway);
        this.transactionRepository = Objects.requireNonNull(transactionRepository);
        this.ledgerRepository = Objects.requireNonNull(ledgerRepository);
        this.transactionManager = Objects.requireNonNull(transactionManager);
        this.metrics = Objects.requireNonNull(metrics);
        this.trace = trace;
        this.reservationExpiresInMinutes = reservationExpiresInMinutes;
    }

    @Override
    public CreateTransactionOutput execute(final CreateTransactionCommand input) {
        if (input == null) {
            throw new UseCaseInputCannotBeNullException(CreateTransactionUseCase.class);
        }

        return this.trace.traceWithReturn("create-transaction-usecase", (span) -> {
            final var aStartTime = System.currentTimeMillis();

            logger.info("event=pix_transfer_requested fromAccountId={} pixKeyType={} pixKey={} amount={} idempotencyKey={}",
                    input.fromAccountId(), input.pixKeyType(), input.pixKey(), input.amount(), input.idempotencyKey());

            try {
                if (input.amount().isLessThanOrEqual(Money.zero())) {
                    throw DomainException.with("Amount must be greater than zero");
                }

                final var aPreviousTransaction = span.runInSpan("db.transaction.find-by-idempotency-key", () ->
                        this.transactionRepository.transactionOfIdempotencyKey(input.idempotencyKey()));

                if (aPreviousTransaction.isPresent()) {
                    return this.replayOf(aPreviousTransaction.get(), input);
                }

                final var aPixKeyResponse = span.runInSpan("gateway.pixkey.find", () -> this.pixKeyGateway.pixKeyOfActiveByValue(input.pixKeyType(), input.pixKey()));

                final var aFromAccount = span.runInSpan("gateway.account.find-source", () -> this.accountGateway.accountOfId(input.fromAccountId()));

                if (!aFromAccount.status().equals(AccountStatus.ACTIVE)) {
                    throw new AccountIsNotActiveException("From");
                }

                final var aToAccount = span.runInSpan("gateway.account.find-destination", () -> this.accountGateway.accountOfId(aPixKeyResponse.accountId()));

                if (!aToAccount.status().equals(AccountStatus.ACTIVE)) {
                    throw new AccountIsNotActiveException("To");
                }

                // TODO: [FRAUDE] Verificação síncrona de risco antes da reserva
                // TODO adicionar a location, ja recebo o ip no input, so falta chamar um gateway pra pegar a location, e ai passar para o assess
                // ou enviar o ip pro assess e ele chama o gateway (acho melhor)
//                final var fraudResult = this.fraudGateway.assess(Attempt.pix(
//                        input.idempotencyKey(),
//                        aFromAccount.accountId().value().toString(),
//                        aToAccount.accountId().value().toString(),
//                        input.pixKey(),
//                        aPixKeyResponse.pixKeyCreatedAt(),
//                        input.amount(),
//                        InstantUtils.now(),
//                        aToAccount.createdAt(),
//                        new RequestContext(input.ip())
//                ));
                // TODO posso trazer o pixkey do aPixKeyResponse, no formato esperado
                final var fraudResult = span.runInSpan("gateway.fraud.assess", () -> this.fraudGateway.assess(new FraudGateway.AttemptRequest(
                        input.idempotencyKey(),
                        aFromAccount.accountId().value().toString(),
                        aToAccount.accountId().value().toString(),
                        input.amount(),
                        aToAccount.createdAt(),
                        new ChannelDetails.Pix(input.pixKey(), aPixKeyResponse.pixKeyCreatedAt()),
                        new RequestContext(input.ip())
                )));

                if (fraudResult.verdict().equals(Verdict.DENY)) {
                    // TODO Improve this exception using a custom exception or store transaction with fraud deny and return this
                    throw new FraudDenyException();
                }

                if (fraudResult.verdict().equals(Verdict.MANUAL_REVIEW)) {
                    // In future handle this, but at this moment throw internal error or domain exception with manual review requested
                    // but at this moment not implemented
                    throw InternalErrorException.with("Manual review not implemented");
                }

                final var aTransaction = Transaction.newTransaction(
                        aFromAccount.accountId(),
                        aToAccount.accountId(),
                        aPixKeyResponse.pixKeyId(),
                        input.amount(),
                        TransactionType.TRANSFER,
                        DepositSource.EXTERNAL,
                        input.idempotencyKey()
                );

                final var aReservation = LedgerReservation.newReservation(
                        aTransaction.getId(),
                        aFromAccount.accountId(),
                        input.amount(),
                        Instant.now().plus(reservationExpiresInMinutes, ChronoUnit.MINUTES)
                );

                CreateTransactionOutput aOutput;

                try {
                    aOutput = this.transactionManager.execute(() -> {
                        span.runInSpan("db.ledger.lock-accounts-balance-state",
                                () -> this.ledgerRepository.lockAccountsInOrder(List.of(aFromAccount.accountId(), aToAccount.accountId())));

                        span.runInSpan("db.ledger.reserve", () -> this.ledgerRepository.createReservation(aReservation));

                        aTransaction.complete();
                        span.runInSpan("db.transaction.save", () -> this.transactionRepository.save(aTransaction));

                        final var debitEntry = LedgerEntry.newDebit(aFromAccount.accountId(), aTransaction.getId(), input.amount());
                        final var creditEntry = LedgerEntry.newCredit(aToAccount.accountId(), aTransaction.getId(), input.amount());

                        span.runInSpan("db.ledger.save-all", () -> this.ledgerRepository.saveAll(List.of(debitEntry, creditEntry)));

                        // 3. CONFIRMAÇÃO DA RESERVA
                        span.runInSpan("db.ledger.confirm-reservation", () -> this.ledgerRepository.confirmReservation(aTransaction.getId()));

                        // TODO: [FRAUDE] Disparar evento para análise assíncrona

                        return CreateTransactionOutput.from(aTransaction);
                    });
                } catch (DuplicateIdempotencyKeyException ex) {
                    final var aPreviousTransactionStored = span.runInSpan("db.transaction.find-by-idempotency-key", () ->
                            this.transactionRepository.transactionOfIdempotencyKey(input.idempotencyKey()));

                    if (aPreviousTransactionStored.isEmpty()) {
                        throw ConflictException.with(
                                "A request with this idempotency key is still being processed",
                                "CONFLICT_IDEMPOTENCY_KEY_IN_PROGRESS"
                        );
                    }

                    return this.replayOf(aPreviousTransactionStored.get(), input);
                }

                this.metrics.incrementCounter("application_usecase_invocations_total", 1, Map.of(
                        "usecase", "pix_transfer",
                        "outcome", "success",
                        "error_code", "none"
                ));

                logger.info("event=pix_transfer_completed transactionId={} fromAccountId={} toAccountId={} amount={} idempotencyKey={}",
                        aTransaction.getId().value().toString(),
                        aFromAccount.accountId().value().toString(),
                        aToAccount.accountId().value().toString(),
                        aTransaction.getAmount().amount(),
                        aTransaction.getIdempotencyKey()
                );

                return aOutput;

            } catch (final Exception ex) {
                this.metrics.incrementCounter("application_usecase_invocations_total", 1, Map.of(
                        "usecase", "pix_transfer",
                        "outcome", "error",
                        "error_code", ex instanceof NoStackTraceException noStackTrace ? noStackTrace.getErrorCode() : "unexpected"
                ));

                if (ex instanceof InternalErrorException internalError) {
                    logger.error("event=pix_transfer_error errorCode={} reason={} idempotencyKey={}",
                            internalError.getErrorCode(),
                            internalError.getMessage(),
                            input.idempotencyKey(),
                            ex
                    );
                } else if (ex instanceof NoStackTraceException exception) {
                    logger.warn("event=pix_transfer_rejected errorCode={} reason={} idempotencyKey={}",
                            exception.getErrorCode(),
                            exception.getMessage(),
                            input.idempotencyKey()
                    );
                } else {
                    logger.error("event=pix_transfer_unexpected_error idempotencyKey={}", input.idempotencyKey(), ex);
                }

                throw ex;
            } finally {
                final var aDuration = System.currentTimeMillis() - aStartTime;
                this.metrics.recordTime("application_usecase_duration", aDuration, Map.of(
                        "usecase", "pix_transfer"
                ));
            }
        });
    }

    private CreateTransactionOutput replayOf(final Transaction aPreviousTransaction, final CreateTransactionCommand aInput) {
        if (!isSameRequest(aPreviousTransaction, aInput)) {
            throw new IdempotencyKeyReusedException();
        }

        this.metrics.incrementCounter("application_usecase_invocations_total", 1, Map.of(
                "usecase", "pix_transfer",
                "outcome", "replayed",
                "error_code", "none"
        ));

        logger.info("event=pix_transfer_replayed transactionId={} idempotencyKey={}",
                aPreviousTransaction.getId().value().toString(), aPreviousTransaction.getIdempotencyKey());

        return CreateTransactionOutput.from(aPreviousTransaction);
    }

    // TODO needed more robust comparison
    private static boolean isSameRequest(final Transaction aPreviousTransaction, final CreateTransactionCommand aInput) {
        return aPreviousTransaction.getFromAccountId().value().toString().equalsIgnoreCase(aInput.fromAccountId())
                && aPreviousTransaction.getAmount().amount().compareTo(aInput.amount().amount()) == 0;
    }
}
