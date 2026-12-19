package com.payment.system.application.usecases.transactions.create;

import com.payment.system.application.UseCaseTest;
import com.payment.system.application.exceptions.*;
import com.payment.system.application.gateways.AccountGateway;
import com.payment.system.application.gateways.FraudGateway;
import com.payment.system.application.gateways.PixKeyGateway;
import com.payment.system.application.repositories.LedgerRepository;
import com.payment.system.application.repositories.TransactionRepository;
import com.payment.system.application.wrapper.TransactionManager;
import com.payment.system.domain.accounts.Account;
import com.payment.system.domain.accounts.AccountId;
import com.payment.system.domain.accounts.AccountStatus;
import com.payment.system.domain.exceptions.*;
import com.payment.system.domain.frauds.Assessment;
import com.payment.system.domain.frauds.Verdict;
import com.payment.system.domain.pixkeys.PixKey;
import com.payment.system.domain.pixkeys.PixKeyId;
import com.payment.system.domain.pixkeys.PixKeyType;
import com.payment.system.domain.transactions.DepositSource;
import com.payment.system.domain.transactions.Transaction;
import com.payment.system.domain.transactions.TransactionType;
import com.payment.system.domain.utils.IdentifierUtils;
import com.payment.system.domain.utils.InstantUtils;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

class CreateTransactionUseCaseTest extends UseCaseTest {

    @Mock
    private AccountGateway accountGateway;

    @Mock
    private PixKeyGateway pixKeyGateway;

    @Mock
    private FraudGateway fraudGateway;

    @Mock
    private LedgerRepository ledgerRepository;

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private TransactionManager transactionManager;

    private int reservationExpiresInMinutes = 10;

    private CreateTransactionUseCase useCase;

    @BeforeEach
    void setup() {
        useCase = new DefaultCreateTransactionUseCase(
                accountGateway,
                pixKeyGateway,
                fraudGateway,
                transactionRepository,
                ledgerRepository,
                transactionManager,
                metrics,
                applicationLogger,
                tracerWrapper,
                reservationExpiresInMinutes
        );
    }

    private CreateTransactionCommand commandOf(final AccountId from, final BigDecimal amount, final String idempotencyKey) {
        return CreateTransactionCommand.with(
                from.value().toString(),
                "pix",
                PixKeyType.RANDOM.name(),
                amount,
                idempotencyKey,
                "120.57.189.108"
        );
    }

    private Transaction aCompletedTransaction(final AccountId from, final AccountId to, final CreateTransactionCommand command) {
        final var aTransaction = Transaction.newTransaction(
                from,
                to,
                new PixKeyId(IdentifierUtils.generateNewMonotonicULID()),
                command.amount(),
                TransactionType.TRANSFER,
                DepositSource.EXTERNAL,
                command.idempotencyKey()
        );
        aTransaction.complete();
        return aTransaction;
    }

    private void mockValidFlow(final AccountId from, final AccountId to) {
        final var accountCreatedAt = InstantUtils.now().minus(10, ChronoUnit.DAYS);
        final var pixKeyId = new PixKeyId(IdentifierUtils.generateNewMonotonicULID());

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true, pixKeyId, to.value().toString(), InstantUtils.now()));

        Mockito.when(accountGateway.accountOfId(from.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, from, accountCreatedAt));

        Mockito.when(accountGateway.accountOfId(to.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, to, accountCreatedAt));

        Mockito.when(fraudGateway.assess(Mockito.any()))
                .thenReturn(new FraudGateway.AssessmentResponse(Verdict.APPROVE, 0.15, List.of(), false));
    }

    @Test
    void givenAValidCommand_whenExecute_shouldCreateTransaction() {
        final var fromAccount = Account.newAccount("user-1234");
        final var toAccount = Account.newAccount("user-6789");
        final var accountCreatedAt = InstantUtils.now().minus(10, ChronoUnit.DAYS);
        final var pixKeyId = new PixKeyId(IdentifierUtils.generateNewMonotonicULID());
        final var pixKeyCreatedAt = InstantUtils.now();
        final var idempotencyKey = "idem-123";
        final var amount = BigDecimal.TEN;
        final var ip = "120.57.189.108";

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true, pixKeyId, toAccount.getId().value().toString(), pixKeyCreatedAt));

        Mockito.when(accountGateway.accountOfId(fromAccount.getId().value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, fromAccount.getId(), accountCreatedAt));

        Mockito.when(accountGateway.accountOfId(toAccount.getId().value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, toAccount.getId(), accountCreatedAt));

        Mockito.when(fraudGateway.assess(Mockito.any()))
                .thenReturn(new FraudGateway.AssessmentResponse(Verdict.APPROVE, 0.15, List.of(), false));

        Mockito.when(transactionRepository.save(any(Transaction.class)))
                .thenAnswer(returnsFirstArg());

        final var command = CreateTransactionCommand.with(
                fromAccount.getId().value().toString(),
                "pix-key-value",
                PixKeyType.RANDOM.name(),
                amount,
                idempotencyKey,
                ip
        );

        final var output = Assertions.assertDoesNotThrow(() -> useCase.execute(command));

        Assertions.assertNotNull(output);

        Mockito.verify(accountGateway, Mockito.times(2)).accountOfId(anyString());
        Mockito.verify(pixKeyGateway, Mockito.times(1)).pixKeyOfActiveByValue(anyString(), anyString());
        Mockito.verify(ledgerRepository, Mockito.times(1)).createReservation(any());
        Mockito.verify(ledgerRepository, Mockito.times(1)).saveAll(any());
        Mockito.verify(transactionRepository, Mockito.times(1)).save(any());
        Mockito.verify(ledgerRepository, Mockito.times(1)).confirmReservation(any());
    }

    @Test
    void givenNullCommand_whenExecute_shouldThrowException() {
        final var expectedErrorMessage = "Input to CreateTransactionUseCase cannot be null";

        final var aException = Assertions.assertThrows(
                UseCaseInputCannotBeNullException.class,
                () -> useCase.execute(null)
        );

        Assertions.assertEquals(expectedErrorMessage, aException.getMessage());

        Mockito.verifyNoInteractions(transactionRepository);
    }

    @Test
    void givenAmountLessThanOrEqualZero_whenExecute_shouldThrowException() {
        final var expectedErrorMessage = "Amount must be greater than zero";

        final var command = CreateTransactionCommand.with(
                "acc",
                "pix",
                "random",
                BigDecimal.ZERO,
                "idem",
                "120.57.189.108"
        );

        final var aException = Assertions.assertThrows(
                DomainException.class,
                () -> useCase.execute(command)
        );

        Assertions.assertEquals(expectedErrorMessage, aException.getMessage());
    }

    @Test
    void givenFromAccountNotFound_whenExecute_shouldThrowNotFoundException() {
        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true,
                        new PixKeyId(IdentifierUtils.generateNewMonotonicULID()), "to-acc", InstantUtils.now()));

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(accountGateway.accountOfId("acc"))
                .thenThrow(NotFoundException.with(Account.class, "acc").get());

        final var expectedErrorMessage = "Account with id acc was not found";

        final var command = CreateTransactionCommand.with(
                "acc",
                "pix",
                "random",
                BigDecimal.TEN,
                "idem",
                "120.57.189.108"
        );

        final var aException = Assertions.assertThrows(NotFoundException.class, () -> useCase.execute(command));

        Assertions.assertEquals(expectedErrorMessage, aException.getMessage());
    }

    @Test
    void givenFromAccountInactive_whenExecute_shouldThrowAccountIsNotActiveException() {
        final var accountId = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var accountCreatedAt = InstantUtils.now().minus(10, ChronoUnit.DAYS);

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true, new PixKeyId(IdentifierUtils.generateNewMonotonicULID()), "to-acc", InstantUtils.now()));

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(accountGateway.accountOfId(accountId.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.BLOCKED, accountId, accountCreatedAt));

        final var command = CreateTransactionCommand.with(
                accountId.value().toString(),
                "pix",
                "random",
                BigDecimal.TEN,
                "idem",
                "120.57.189.108"
        );

        Assertions.assertThrows(AccountIsNotActiveException.class, () -> useCase.execute(command));
    }

    @Test
    void givenPixKeyNotFound_whenExecute_shouldThrowNotFoundException() {
        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenThrow(NotFoundException.with(PixKey.class, "value", "pix").get());

        final var command = CreateTransactionCommand.with(
                "acc",
                "pix",
                "random",
                BigDecimal.TEN,
                "idem",
                "120.57.189.108"
        );

        final var aException = Assertions.assertThrows(NotFoundException.class, () -> useCase.execute(command));

        Assertions.assertEquals("PixKey with value pix was not found", aException.getMessage());
    }

    @Test
    void givenToAccountInactive_whenExecute_shouldThrowAccountIsNotActiveException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var accountCreatedAt = InstantUtils.now().minus(10, ChronoUnit.DAYS);
        final var pixKeyId = new PixKeyId(IdentifierUtils.generateNewMonotonicULID());

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true, pixKeyId, to.value().toString(), InstantUtils.now()));

        Mockito.when(accountGateway.accountOfId(from.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, from, accountCreatedAt));

        Mockito.when(accountGateway.accountOfId(to.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.BLOCKED, to, accountCreatedAt));

        final var command = CreateTransactionCommand.with(
                from.value().toString(),
                "pix",
                "random",
                BigDecimal.TEN,
                "idem",
                "120.57.189.108"
        );

        Assertions.assertThrows(AccountIsNotActiveException.class, () -> useCase.execute(command));
    }

    @Test
    void givenInsufficientFunds_whenExecute_shouldThrowInsufficientFundsException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var accountCreatedAt = InstantUtils.now().minus(10, ChronoUnit.DAYS);
        final var pixKeyId = new PixKeyId(IdentifierUtils.generateNewMonotonicULID());

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true, pixKeyId, to.value().toString(), InstantUtils.now()));

        Mockito.when(accountGateway.accountOfId(from.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, from, accountCreatedAt));

        Mockito.when(accountGateway.accountOfId(to.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, to, accountCreatedAt));

        Mockito.when(fraudGateway.assess(Mockito.any()))
                .thenReturn(new FraudGateway.AssessmentResponse(Verdict.APPROVE, 0.15, List.of(), false));

        Mockito.doThrow(new InsufficientFundsException())
                .when(ledgerRepository).createReservation(any());

        final var command = CreateTransactionCommand.with(
                from.value().toString(),
                "pix",
                "random",
                BigDecimal.TEN,
                "idem",
                "120.57.189.108"
        );

        Assertions.assertThrows(InsufficientFundsException.class, () -> useCase.execute(command));
    }

    @Test
    void givenAnInactivePixKey_whenExecute_shouldThrowPixKeyIsNotActiveException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenThrow(new PixKeyIsNotActiveException("pix"));

        final var command = CreateTransactionCommand.with(
                from.value().toString(),
                "pix",
                "random",
                BigDecimal.TEN,
                "idem",
                "120.57.189.108"
        );

        Assertions.assertThrows(PixKeyIsNotActiveException.class, () -> useCase.execute(command));
    }

    @Test
    void givenAnInternalError_whenCreateReservation_shouldThrowInternalErrorException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var accountCreatedAt = InstantUtils.now().minus(10, ChronoUnit.DAYS);
        final var pixKeyId = new PixKeyId(IdentifierUtils.generateNewMonotonicULID());

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true, pixKeyId, to.value().toString(), InstantUtils.now()));

        Mockito.when(accountGateway.accountOfId(from.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, from, accountCreatedAt));

        Mockito.when(accountGateway.accountOfId(to.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, to, accountCreatedAt));

        Mockito.when(fraudGateway.assess(Mockito.any()))
                .thenReturn(new FraudGateway.AssessmentResponse(Verdict.APPROVE, 0.15, List.of(), false));

        Mockito.doThrow(InternalErrorException.with("Database connection error"))
                .when(ledgerRepository).createReservation(any());

        final var command = CreateTransactionCommand.with(
                from.value().toString(),
                "pix",
                "random",
                BigDecimal.TEN,
                "idem",
                "120.57.189.108"
        );

        final var aException = Assertions.assertThrows(InternalErrorException.class, () -> useCase.execute(command));

        Assertions.assertEquals("Database connection error", aException.getMessage());
        Assertions.assertEquals("internal_error", aException.getErrorCode());
    }

    @Test
    void givenRuntimeException_whenCreateReservation_shouldThrowException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var accountCreatedAt = InstantUtils.now().minus(10, ChronoUnit.DAYS);
        final var pixKeyId = new PixKeyId(IdentifierUtils.generateNewMonotonicULID());

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true, pixKeyId, to.value().toString(), InstantUtils.now()));

        Mockito.when(accountGateway.accountOfId(from.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, from, accountCreatedAt));

        Mockito.when(accountGateway.accountOfId(to.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, to, accountCreatedAt));

        Mockito.when(fraudGateway.assess(Mockito.any()))
                .thenReturn(new FraudGateway.AssessmentResponse(Verdict.APPROVE, 0.15, List.of(), false));

        Mockito.doThrow(new RuntimeException("Unexpected error"))
                .when(ledgerRepository).createReservation(any());

        final var command = CreateTransactionCommand.with(
                from.value().toString(),
                "pix",
                "random",
                BigDecimal.TEN,
                "idem",
                "120.57.189.108"
        );

        final var aException = Assertions.assertThrows(RuntimeException.class, () -> useCase.execute(command));

        Assertions.assertEquals("Unexpected error", aException.getMessage());
    }

    @Test
    void givenFraudResultIsDeny_whenCallFraudService_shouldThrowException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var accountCreatedAt = InstantUtils.now().minus(10, ChronoUnit.DAYS);
        final var pixKeyId = new PixKeyId(IdentifierUtils.generateNewMonotonicULID());

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true, pixKeyId, to.value().toString(), InstantUtils.now()));

        Mockito.when(accountGateway.accountOfId(from.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, from, accountCreatedAt));

        Mockito.when(accountGateway.accountOfId(to.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, to, accountCreatedAt));

        Mockito.when(fraudGateway.assess(Mockito.any()))
                .thenReturn(new FraudGateway.AssessmentResponse(Verdict.DENY, 0.90, List.of("AMOUNT_LIMIT"), false));

        final var command = CreateTransactionCommand.with(
                from.value().toString(),
                "pix",
                "random",
                new BigDecimal("10000.00"),
                "idem",
                "120.57.189.108"
        );

        final var aException = Assertions.assertThrows(FraudDenyException.class, () -> useCase.execute(command));

        Assertions.assertEquals("Transaction rejected by fraud analysis", aException.getMessage());
    }

    @Test
    void givenFraudResultIsManualReview_whenCallFraudService_shouldThrowException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var accountCreatedAt = InstantUtils.now().minus(10, ChronoUnit.DAYS);
        final var pixKeyId = new PixKeyId(IdentifierUtils.generateNewMonotonicULID());

        Mockito.when(transactionManager.execute(any()))
                .thenAnswer(invocation -> invocation.getArgument(0, Supplier.class).get());

        Mockito.when(pixKeyGateway.pixKeyOfActiveByValue(anyString(), anyString()))
                .thenReturn(new PixKeyGateway.PixKeyActiveResponse(true, pixKeyId, to.value().toString(), InstantUtils.now()));

        Mockito.when(accountGateway.accountOfId(from.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, from, accountCreatedAt));

        Mockito.when(accountGateway.accountOfId(to.value().toString()))
                .thenReturn(new AccountGateway.AccountResponse(AccountStatus.ACTIVE, to, accountCreatedAt));

        Mockito.when(fraudGateway.assess(Mockito.any()))
                .thenReturn(new FraudGateway.AssessmentResponse(Verdict.MANUAL_REVIEW, 0.75, List.of("NEW_PAYEER"), false));

        final var command = CreateTransactionCommand.with(
                from.value().toString(),
                "pix",
                "random",
                new BigDecimal("3000.00"),
                "idem",
                "120.57.189.108"
        );

        final var aException = Assertions.assertThrows(InternalErrorException.class, () -> useCase.execute(command));

        Assertions.assertEquals("Manual review not implemented", aException.getMessage());
    }

    @Test
    void givenAnExistingTransactionWithTheSameIdempotencyKey_whenExecute_shouldReturnTheOriginalOutput() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var command = commandOf(from, BigDecimal.TEN, "idem-123");
        final var existing = aCompletedTransaction(from, to, command);

        Mockito.when(transactionRepository.transactionOfIdempotencyKey("idem-123"))
                .thenReturn(Optional.of(existing));

        final var output = Assertions.assertDoesNotThrow(() -> useCase.execute(command));

        Assertions.assertEquals(CreateTransactionOutput.from(existing), output);

        Mockito.verify(transactionRepository, Mockito.never()).save(any());
        Mockito.verifyNoInteractions(pixKeyGateway, accountGateway, fraudGateway, ledgerRepository, transactionManager);
    }

    @Test
    void givenAnExistingTransactionWithSameKeyAndTheAmountInADifferentScale_whenExecute_shouldReturnTheOriginalOutput() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var existing = aCompletedTransaction(from, to, commandOf(from, new BigDecimal("10"), "idem-123"));
        final var command = commandOf(from, new BigDecimal("10.00"), "idem-123");

        Mockito.when(transactionRepository.transactionOfIdempotencyKey("idem-123"))
                .thenReturn(Optional.of(existing));

        final var output = Assertions.assertDoesNotThrow(() -> useCase.execute(command));

        Assertions.assertEquals(CreateTransactionOutput.from(existing), output);
    }

    @Test
    void givenAnExistingTransactionWithSameKeyAndDifferentAmount_whenExecute_shouldThrowIdempotencyKeyReusedException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var existing = aCompletedTransaction(from, to, commandOf(from, BigDecimal.TEN, "idem-123"));
        final var command = commandOf(from, new BigDecimal("20"), "idem-123");

        Mockito.when(transactionRepository.transactionOfIdempotencyKey("idem-123"))
                .thenReturn(Optional.of(existing));

        final var aException = Assertions.assertThrows(IdempotencyKeyReusedException.class, () -> useCase.execute(command));

        Assertions.assertEquals("Idempotency key was already used with a different request", aException.getMessage());

        Mockito.verify(transactionRepository, Mockito.never()).save(any());
        Mockito.verifyNoInteractions(pixKeyGateway, accountGateway, fraudGateway, ledgerRepository, transactionManager);
    }

    @Test
    void givenAnExistingTransactionWithSameKeyAndDifferentFromAccount_whenExecute_shouldThrowIdempotencyKeyReusedException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var otherFrom = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var existing = aCompletedTransaction(from, to, commandOf(from, BigDecimal.TEN, "idem-123"));
        final var command = commandOf(otherFrom, BigDecimal.TEN, "idem-123");

        Mockito.when(transactionRepository.transactionOfIdempotencyKey("idem-123"))
                .thenReturn(Optional.of(existing));

        Assertions.assertThrows(IdempotencyKeyReusedException.class, () -> useCase.execute(command));

        Mockito.verifyNoInteractions(pixKeyGateway, accountGateway, fraudGateway, ledgerRepository, transactionManager);
    }

    @Test
    void givenADuplicateIdempotencyKeyOnSave_whenExecute_shouldReturnTheOriginalOutput() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var command = commandOf(from, BigDecimal.TEN, "idem-123");
        final var existing = aCompletedTransaction(from, to, command);

        mockValidFlow(from, to);

        // 1ª leitura (começo): vazia. 2ª leitura (depois da corrida): a original
        Mockito.when(transactionRepository.transactionOfIdempotencyKey("idem-123"))
                .thenReturn(Optional.empty(), Optional.of(existing));

        Mockito.when(transactionRepository.save(any(Transaction.class)))
                .thenThrow(new DuplicateIdempotencyKeyException("idem-123"));

        final var output = Assertions.assertDoesNotThrow(() -> useCase.execute(command));

        Assertions.assertEquals(CreateTransactionOutput.from(existing), output);

        Mockito.verify(transactionRepository, Mockito.times(2)).transactionOfIdempotencyKey("idem-123");
        Mockito.verify(transactionRepository, Mockito.times(1)).save(any());
        Mockito.verify(ledgerRepository, Mockito.never()).saveAll(any());
        Mockito.verify(ledgerRepository, Mockito.never()).confirmReservation(any());
    }

    @Test
    void givenADuplicateIdempotencyKeyOnSaveWithDifferentAmount_whenExecute_shouldThrowIdempotencyKeyReusedException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var existing = aCompletedTransaction(from, to, commandOf(from, BigDecimal.TEN, "idem-123"));
        final var command = commandOf(from, new BigDecimal("20"), "idem-123");

        mockValidFlow(from, to);

        Mockito.when(transactionRepository.transactionOfIdempotencyKey("idem-123"))
                .thenReturn(Optional.empty(), Optional.of(existing));

        Mockito.when(transactionRepository.save(any(Transaction.class)))
                .thenThrow(new DuplicateIdempotencyKeyException("idem-123"));

        Assertions.assertThrows(IdempotencyKeyReusedException.class, () -> useCase.execute(command));

        Mockito.verify(ledgerRepository, Mockito.never()).confirmReservation(any());
    }

    @Test
    void givenADuplicateIdempotencyKeyOnSaveAndNoOriginalFound_whenExecute_shouldThrowConflictException() {
        final var from = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var to = new AccountId(IdentifierUtils.generateNewMonotonicULID());
        final var command = commandOf(from, BigDecimal.TEN, "idem-123");

        mockValidFlow(from, to);

        Mockito.when(transactionRepository.transactionOfIdempotencyKey("idem-123"))
                .thenReturn(Optional.empty());

        Mockito.when(transactionRepository.save(any(Transaction.class)))
                .thenThrow(new DuplicateIdempotencyKeyException("idem-123"));

        final var aException = Assertions.assertThrows(ConflictException.class, () -> useCase.execute(command));

        Assertions.assertEquals("A request with this idempotency key is still being processed", aException.getMessage());
    }
}
