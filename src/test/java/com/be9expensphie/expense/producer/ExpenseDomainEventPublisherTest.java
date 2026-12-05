package com.be9expensphie.expense.producer;

import com.be9expensphie.common.event.DomainEvent;
import com.be9expensphie.common.event.ExpenseEvent;
import com.be9expensphie.common.event.WebSocketEvent;
import com.be9expensphie.expense.domain.event.ExpenseApproved;
import com.be9expensphie.expense.domain.event.ExpenseCreated;
import com.be9expensphie.expense.domain.event.ExpenseDomainEvent;
import com.be9expensphie.expense.domain.event.ExpenseRejected;
import com.be9expensphie.expense.domain.event.ExpenseReversalCancelled;
import com.be9expensphie.expense.domain.event.ExpenseReversalStarted;
import com.be9expensphie.expense.domain.event.ExpenseReversed;
import com.be9expensphie.expense.domain.event.ExpenseUpdated;
import com.be9expensphie.expense.entity.ExpenseEntity;
import com.be9expensphie.expense.entity.ExpenseFixtures;
import com.be9expensphie.expense.enums.ExpenseStatus;
import com.be9expensphie.expense.outbox.OutboxWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/*
 * The domain-to-wire mapping. The eventType strings, topics and key are a
 * contract with settlement-service and the websocket gateway, so they are
 * pinned here rather than left to the service tests.
 *
 * OutboxWriter is subclassed, not mocked: the inline mock maker cannot
 * instrument concrete classes on the JDK these tests run under.
 */
class ExpenseDomainEventPublisherTest {

    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final long HOUSEHOLD = ExpenseFixtures.HOUSEHOLD_ID;

    private record Written(String topic, String key, DomainEvent payload) {}

    private static class RecordingOutbox extends OutboxWriter {
        final List<Written> written = new ArrayList<>();

        RecordingOutbox() { super(null, null); }

        @Override
        public void write(String topic, String aggregateId, DomainEvent event) {
            written.add(new Written(topic, aggregateId, event));
        }
    }

    private RecordingOutbox outbox;
    private ExpenseDomainEventPublisher publisher;

    @BeforeEach
    void setUp() {
        outbox = new RecordingOutbox();
        publisher = new ExpenseDomainEventPublisher(outbox, e -> { });
    }

    private void publish(ExpenseStatus status, ExpenseDomainEvent event) {
        publisher.publish(ExpenseFixtures.expense(42L, status), List.of(event));
    }

    private List<String> topics() {
        return outbox.written.stream().map(Written::topic).toList();
    }

    private ExpenseEvent onlyExpenseEvent() {
        return outbox.written.stream()
                .filter(w -> w.topic().equals("expense-events"))
                .map(w -> (ExpenseEvent) w.payload())
                .reduce((a, b) -> { throw new AssertionError("more than one expense event"); })
                .orElseThrow();
    }

    @Test
    void createdIsAnExpenseEventOnly() {
        publish(ExpenseStatus.PENDING, new ExpenseCreated(HOUSEHOLD, 11L, new BigDecimal("100.00"),
                "AUD", List.of(), NOW));

        assertThat(topics()).containsExactly("expense-events");
        assertThat(onlyExpenseEvent().getEventType()).isEqualTo("EXPENSE_CREATED");
    }

    @Test
    void updatedIsAnExpenseEventOnly() {
        publish(ExpenseStatus.PENDING, new ExpenseUpdated(HOUSEHOLD, new BigDecimal("100.00"),
                "AUD", List.of(), NOW));

        assertThat(topics()).containsExactly("expense-events");
        assertThat(onlyExpenseEvent().getEventType()).isEqualTo("EXPENSE_UPDATED");
    }

    /* The one settlement-service acts on: it needs the id, the splits and the household. */
    @Test
    void approvedCarriesTheFullSnapshotAndPushesToClients() {
        publish(ExpenseStatus.APPROVED, new ExpenseApproved(HOUSEHOLD, NOW));

        assertThat(topics()).containsExactly("expense-events", "websocket-events");
        ExpenseEvent e = onlyExpenseEvent();
        assertThat(e.getEventType()).isEqualTo("EXPENSE_APPROVED");
        assertThat(e.getExpenseId()).isEqualTo(42L);
        assertThat(e.getHouseholdId()).isEqualTo(HOUSEHOLD);
        assertThat(e.getStatus()).isEqualTo("APPROVED");
        assertThat(e.getSplits()).extracting(ExpenseEvent.SplitDetail::getMemberId)
                .containsExactlyInAnyOrder(ExpenseFixtures.CREATOR_ID, ExpenseFixtures.ADMIN_ID);
    }

    @Test
    void rejectedPushesToClients() {
        publish(ExpenseStatus.REJECTED, new ExpenseRejected(HOUSEHOLD, NOW));

        assertThat(topics()).containsExactly("expense-events", "websocket-events");
        WebSocketEvent ws = (WebSocketEvent) outbox.written.get(1).payload();
        assertThat(ws.getDestination()).isEqualTo("/topic/households/" + HOUSEHOLD + "/expense");
        assertThat(ws.getPayload()).contains("\"eventType\":\"EXPENSE_REJECTED\"");
    }

    /* Keyed by household so one household's messages stay ordered on one partition. */
    @Test
    void everyMessageIsKeyedByHousehold() {
        publish(ExpenseStatus.APPROVED, new ExpenseApproved(HOUSEHOLD, NOW));

        assertThat(outbox.written).extracting(Written::key).containsOnly(String.valueOf(HOUSEHOLD));
    }

    @Test
    void anUnsavedExpenseIsRefusedAndNothingIsWritten() {
        ExpenseEntity unsaved = ExpenseFixtures.expense(null, ExpenseStatus.APPROVED);

        assertThatThrownBy(() -> publisher.publish(unsaved, List.of(new ExpenseApproved(HOUSEHOLD, NOW))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(outbox.written).isEmpty();
    }

    /* ---------- reversal ---------- */

    /*
     * Every reversal step changes the status a client is looking at, so each
     * is pushed. settlement-service gets them on expense-events too and ignores
     * them: it decided the reversal before expense-service heard back.
     */
    @Test
    void reversalStartedIsAnExpenseEventAndAPush() {
        publish(ExpenseStatus.REVERSING, new ExpenseReversalStarted(HOUSEHOLD, NOW));

        assertThat(topics()).containsExactly("expense-events", "websocket-events");
        assertThat(onlyExpenseEvent().getEventType()).isEqualTo("EXPENSE_REVERSAL_STARTED");
        assertThat(onlyExpenseEvent().getStatus()).isEqualTo("REVERSING");
    }

    @Test
    void reversedIsAnExpenseEventAndAPush() {
        publish(ExpenseStatus.REVERSED, new ExpenseReversed(HOUSEHOLD, NOW));

        assertThat(topics()).containsExactly("expense-events", "websocket-events");
        assertThat(onlyExpenseEvent().getEventType()).isEqualTo("EXPENSE_REVERSED");
    }

    @Test
    void reversalCancelledIsAnExpenseEventAndAPush() {
        publish(ExpenseStatus.APPROVED, new ExpenseReversalCancelled(HOUSEHOLD, NOW));

        assertThat(topics()).containsExactly("expense-events", "websocket-events");
        assertThat(onlyExpenseEvent().getEventType()).isEqualTo("EXPENSE_REVERSAL_CANCELLED");
    }
}
