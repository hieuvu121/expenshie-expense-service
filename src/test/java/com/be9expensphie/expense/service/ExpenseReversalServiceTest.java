package com.be9expensphie.expense.service;

import com.be9expensphie.common.event.ExpenseEvent;
import com.be9expensphie.common.event.ExpenseReversalDecided;
import com.be9expensphie.common.event.ReversalOutcome;
import com.be9expensphie.expense.entity.ExpenseEntity;
import com.be9expensphie.expense.entity.ExpenseReversal;
import com.be9expensphie.expense.entity.HouseholdMemberSummary;
import com.be9expensphie.expense.enums.ExpenseStatus;
import com.be9expensphie.common.enums.HouseholdRole;
import com.be9expensphie.expense.enums.Method;
import com.be9expensphie.expense.enums.ReversalState;
import com.be9expensphie.expense.exception.InvalidExpenseStatusException;
import com.be9expensphie.expense.outbox.OutboxWriter;
import com.be9expensphie.expense.producer.ExpenseDomainEventPublisher;
import com.be9expensphie.expense.repository.ExpenseRepository;
import com.be9expensphie.expense.repository.ExpenseReversalRepository;
import com.be9expensphie.expense.repository.HouseholdMemberSummaryRepository;
import com.be9expensphie.common.event.DomainEvent;
import com.be9expensphie.expense.entity.ExpenseFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The expense side of the saga.
 *
 * The admin is told REVERSING, never "reversed", which is what makes the
 * compensation acceptable: when settlement-service refuses, nothing already
 * promised has to be retracted.
 *
 * OutboxWriter is subclassed rather than mocked -- concrete classes cannot be
 * instrumented by the inline mock maker on JDK 25.
 */
@ExtendWith(MockitoExtension.class)
class ExpenseReversalServiceTest {

    private static final long HOUSEHOLD_ID = 3L;
    private static final long EXPENSE_ID = 42L;
    private static final long USER_ID = 7L;
    private static final String SAGA = "saga-1";

    @Mock private ExpenseRepository expenseRepo;
    @Mock private ExpenseReversalRepository reversalRepo;
    @Mock private HouseholdMemberSummaryRepository membershipRepo;

    private RecordingOutbox outbox;
    private ExpenseReversalService service;

    private record Written(String topic, String key, DomainEvent payload) {}

    private static class RecordingOutbox extends OutboxWriter {
        final List<Written> written = new ArrayList<>();

        RecordingOutbox() {
            super(null, null);
        }

        @Override
        public void write(String topic, String aggregateId, DomainEvent event) {
            written.add(new Written(topic, aggregateId, event));
        }
    }

    @BeforeEach
    void setUp() {
        outbox = new RecordingOutbox();
        ExpenseService expenseService = new ExpenseService(
                expenseRepo, membershipRepo, null, null, null);
        service = new ExpenseReversalService(expenseRepo, reversalRepo, expenseService, outbox,
                new ExpenseDomainEventPublisher(outbox, e -> { }));
    }

    private List<Written> on(String topic) {
        return outbox.written.stream().filter(w -> w.topic().equals(topic)).toList();
    }

    /* The eventType of each expense-events message, in order. */
    private List<String> expenseEventTypes() {
        return on("expense-events").stream()
                .map(w -> ((ExpenseEvent) w.payload()).getEventType())
                .toList();
    }

    private void callerIsAdmin() {
        when(membershipRepo.findByUserIdAndHouseholdIdAndRemovedAtIsNull(USER_ID, HOUSEHOLD_ID))
                .thenReturn(Optional.of(HouseholdMemberSummary.builder()
                        .memberId(11L).householdId(HOUSEHOLD_ID).userId(USER_ID)
                        .fullName("Dana").role(HouseholdRole.ROLE_ADMIN)
                        .build()));
    }

    private ExpenseEntity expense(ExpenseStatus status) {
        ExpenseEntity e = ExpenseFixtures.expense(EXPENSE_ID, status);
        when(expenseRepo.findByIdAndHouseholdId(EXPENSE_ID, HOUSEHOLD_ID)).thenReturn(Optional.of(e));
        return e;
    }

    private static ExpenseReversal reversal(ReversalState state) {
        return ExpenseReversal.builder()
                .sagaId(SAGA).expenseId(EXPENSE_ID).householdId(HOUSEHOLD_ID)
                .state(state).requestedAt(Instant.now()).lastRequestedAt(Instant.now())
                .attempts(1)
                .build();
    }

    @Test
    void requestingMovesTheExpenseToReversingAndAsksSettlementService() {
        callerIsAdmin();
        ExpenseEntity e = expense(ExpenseStatus.APPROVED);
        when(reversalRepo.findByExpenseIdAndState(EXPENSE_ID, ReversalState.AWAITING_SETTLEMENT))
                .thenReturn(Optional.empty());
        when(reversalRepo.save(any(ExpenseReversal.class))).thenAnswer(i -> i.getArgument(0));

        ExpenseReversal saga = service.requestReversal(HOUSEHOLD_ID, EXPENSE_ID, USER_ID);

        assertThat(e.getStatus()).isEqualTo(ExpenseStatus.REVERSING);
        assertThat(saga.getState()).isEqualTo(ReversalState.AWAITING_SETTLEMENT);
        assertThat(on("expense-reversal-requests")).singleElement().satisfies(w ->
                assertThat(w.key()).isEqualTo("42"));
        /* The status change is announced as well, separately from the command. */
        assertThat(expenseEventTypes()).containsExactly("EXPENSE_REVERSAL_STARTED");
        assertThat(on("websocket-events")).hasSize(1);
    }

    @Test
    void onlyAnApprovedExpenseCanBeReversed() {
        callerIsAdmin();
        expense(ExpenseStatus.PENDING);
        when(reversalRepo.findByExpenseIdAndState(EXPENSE_ID, ReversalState.AWAITING_SETTLEMENT))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.requestReversal(HOUSEHOLD_ID, EXPENSE_ID, USER_ID))
                .isInstanceOf(InvalidExpenseStatusException.class);

        assertThat(outbox.written).isEmpty();
    }

    /*
     * Two sagas racing over the same settlements means one gets refused for the
     * other's work, so a repeat request returns the one in flight.
     */
    @Test
    void aSecondRequestReturnsTheReversalAlreadyInFlight() {
        callerIsAdmin();
        expense(ExpenseStatus.REVERSING);
        ExpenseReversal existing = reversal(ReversalState.AWAITING_SETTLEMENT);
        when(reversalRepo.findByExpenseIdAndState(EXPENSE_ID, ReversalState.AWAITING_SETTLEMENT))
                .thenReturn(Optional.of(existing));

        ExpenseReversal saga = service.requestReversal(HOUSEHOLD_ID, EXPENSE_ID, USER_ID);

        assertThat(saga).isSameAs(existing);
        assertThat(outbox.written).isEmpty();
        verify(reversalRepo, never()).save(any());
    }

    @Test
    void acceptedCompletesTheReversal() {
        ExpenseEntity e = ExpenseFixtures.expense(EXPENSE_ID, ExpenseStatus.REVERSING);
        ExpenseReversal saga = reversal(ReversalState.AWAITING_SETTLEMENT);
        when(reversalRepo.findById(SAGA)).thenReturn(Optional.of(saga));
        when(expenseRepo.findById(EXPENSE_ID)).thenReturn(Optional.of(e));

        service.onDecided(ExpenseReversalDecided.builder()
                .sagaId(SAGA).expenseId(EXPENSE_ID)
                .outcome(ReversalOutcome.ACCEPTED).settlementIds(List.of(7L))
                .build());

        assertThat(e.getStatus()).isEqualTo(ExpenseStatus.REVERSED);
        assertThat(saga.getState()).isEqualTo(ReversalState.COMPLETED);
        assertThat(expenseEventTypes()).containsExactly("EXPENSE_REVERSED");
    }

    /** The compensation: a true inverse, straight back to APPROVED. */
    @Test
    void refusedPutsTheExpenseBackAndKeepsTheReason() {
        ExpenseEntity e = ExpenseFixtures.expense(EXPENSE_ID, ExpenseStatus.REVERSING);
        ExpenseReversal saga = reversal(ReversalState.AWAITING_SETTLEMENT);
        when(reversalRepo.findById(SAGA)).thenReturn(Optional.of(saga));
        when(expenseRepo.findById(EXPENSE_ID)).thenReturn(Optional.of(e));

        service.onDecided(ExpenseReversalDecided.builder()
                .sagaId(SAGA).expenseId(EXPENSE_ID)
                .outcome(ReversalOutcome.REFUSED)
                .reason("Cannot reverse: this expense has already been settled")
                .settlementIds(List.of(9L))
                .build());

        assertThat(e.getStatus()).isEqualTo(ExpenseStatus.APPROVED);
        assertThat(saga.getState()).isEqualTo(ReversalState.CANCELLED);
        assertThat(saga.getFailureReason()).contains("already been settled");
        assertThat(expenseEventTypes()).containsExactly("EXPENSE_REVERSAL_CANCELLED");
    }

    /*
     * Settlement-service accepted, but the expense is no longer REVERSING.
     * Retrying cannot fix that, so the saga is closed as FAILED with the
     * aggregate's own explanation rather than thrown back at the consumer.
     */
    @Test
    void acceptedForAnExpenseNotReversingFailsTheSagaWithTheReason() {
        ExpenseEntity e = ExpenseFixtures.expense(EXPENSE_ID, ExpenseStatus.APPROVED);
        ExpenseReversal saga = reversal(ReversalState.AWAITING_SETTLEMENT);
        when(reversalRepo.findById(SAGA)).thenReturn(Optional.of(saga));
        when(expenseRepo.findById(EXPENSE_ID)).thenReturn(Optional.of(e));

        service.onDecided(ExpenseReversalDecided.builder()
                .sagaId(SAGA).expenseId(EXPENSE_ID)
                .outcome(ReversalOutcome.ACCEPTED).settlementIds(List.of(7L))
                .build());

        assertThat(e.getStatus()).isEqualTo(ExpenseStatus.APPROVED);
        assertThat(saga.getState()).isEqualTo(ReversalState.FAILED);
        assertThat(saga.getFailureReason())
                .contains("ACCEPTED", "[7]", "expected REVERSING");
        /* The expense did not move, so it announces nothing. */
        assertThat(outbox.written).isEmpty();
    }

    @Test
    void refusedForAnExpenseNotReversingFailsTheSagaWithTheReason() {
        ExpenseEntity e = ExpenseFixtures.expense(EXPENSE_ID, ExpenseStatus.REVERSED);
        ExpenseReversal saga = reversal(ReversalState.AWAITING_SETTLEMENT);
        when(reversalRepo.findById(SAGA)).thenReturn(Optional.of(saga));
        when(expenseRepo.findById(EXPENSE_ID)).thenReturn(Optional.of(e));

        service.onDecided(ExpenseReversalDecided.builder()
                .sagaId(SAGA).expenseId(EXPENSE_ID)
                .outcome(ReversalOutcome.REFUSED).reason("already settled")
                .settlementIds(List.of(9L))
                .build());

        assertThat(e.getStatus()).isEqualTo(ExpenseStatus.REVERSED);
        assertThat(saga.getState()).isEqualTo(ReversalState.FAILED);
        assertThat(saga.getFailureReason())
                .contains("REFUSED", "already settled", "expected REVERSING");
        assertThat(outbox.written).isEmpty();
    }

    /*
     * The sweep re-requests, so a duplicate reply is routine rather than
     * exceptional. It must not re-open a saga that already finished.
     */
    @Test
    void aDuplicateReplyForAFinishedSagaChangesNothing() {
        ExpenseReversal saga = reversal(ReversalState.COMPLETED);
        when(reversalRepo.findById(SAGA)).thenReturn(Optional.of(saga));

        service.onDecided(ExpenseReversalDecided.builder()
                .sagaId(SAGA).expenseId(EXPENSE_ID)
                .outcome(ReversalOutcome.REFUSED).reason("late refusal")
                .build());

        assertThat(saga.getState()).isEqualTo(ReversalState.COMPLETED);
        assertThat(saga.getFailureReason()).isNull();
        verify(expenseRepo, never()).save(any());
        assertThat(outbox.written).isEmpty();
    }

    @Test
    void aReplyForAnUnknownSagaIsIgnored() {
        when(reversalRepo.findById(SAGA)).thenReturn(Optional.empty());

        service.onDecided(ExpenseReversalDecided.builder()
                .sagaId(SAGA).outcome(ReversalOutcome.ACCEPTED).build());

        verify(expenseRepo, never()).save(any());
    }
}
