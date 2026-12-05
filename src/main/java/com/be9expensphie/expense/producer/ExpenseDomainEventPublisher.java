package com.be9expensphie.expense.producer;

import com.be9expensphie.common.event.ExpenseEvent;
import com.be9expensphie.common.event.WebSocketEvent;
import com.be9expensphie.expense.domain.event.AbstractAggregateDomainEventPublisher;
import com.be9expensphie.expense.domain.event.ExpenseApproved;
import com.be9expensphie.expense.domain.event.ExpenseCreated;
import com.be9expensphie.expense.domain.event.ExpenseDomainEvent;
import com.be9expensphie.expense.domain.event.ExpenseRejected;
import com.be9expensphie.expense.domain.event.ExpenseReversalCancelled;
import com.be9expensphie.expense.domain.event.ExpenseReversalStarted;
import com.be9expensphie.expense.domain.event.ExpenseReversed;
import com.be9expensphie.expense.domain.event.ExpenseUpdated;
import com.be9expensphie.expense.entity.ExpenseEntity;
import com.be9expensphie.expense.outbox.OutboxWriter;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.List;

/*
 * The boundary between the Expense domain events and the messages other
 * services consume. Replaces ExpenseEventProducer and the service's
 * recordEvents(String).
 *
 * For each domain event it decides the wire eventType, builds the integration
 * events, picks the topics and key, and records them in the outbox. Topics
 * and key are unchanged. settlement-service acts on EXPENSE_APPROVED alone, so
 * the other eventTypes -- the reversal ones included -- reach it and are
 * ignored. It needs none of them: on a reversal it decided first and voided
 * its debts before expense-service heard back.
 *
 * The integration ExpenseEvent is a full snapshot built from the aggregate,
 * not from the domain event, which stays lean. That means this must run
 * inside the caller's transaction: ExpenseEntity.splitDetails is lazy and
 * throws LazyInitializationException on a detached entity. It also means the
 * events of one publish call all carry the aggregate's final state -- a
 * born-approved expense's EXPENSE_CREATED says APPROVED, as it did before.
 *
 * Nothing is sent here. OutboxPublisher drains to Kafka after the commit, so
 * a rollback takes the messages with it.
 */
@Component
public class ExpenseDomainEventPublisher
        extends AbstractAggregateDomainEventPublisher<ExpenseEntity, ExpenseDomainEvent> {

    static final String EXPENSE_TOPIC = "expense-events";
    static final String WEBSOCKET_TOPIC = "websocket-events";

    private final OutboxWriter outbox;

    public ExpenseDomainEventPublisher(OutboxWriter outbox, ApplicationEventPublisher springEvents) {
        super(ExpenseEntity.class, ExpenseEntity::getId, springEvents);
        this.outbox = outbox;
    }

    @Override
    protected void handle(ExpenseEntity expense, Object expenseId, ExpenseDomainEvent event) {
        /*
         * Keyed by household, not by expense id, as before: every message for
         * a household lands on one partition in order, and changing the key
         * would reshuffle that.
         */
        String key = String.valueOf(expense.getHouseholdId());

        String eventType = switch (event) {
            case ExpenseCreated e -> "EXPENSE_CREATED";
            case ExpenseUpdated e -> "EXPENSE_UPDATED";
            case ExpenseApproved e -> "EXPENSE_APPROVED";
            case ExpenseRejected e -> "EXPENSE_REJECTED";
            case ExpenseReversalStarted e -> "EXPENSE_REVERSAL_STARTED";
            case ExpenseReversed e -> "EXPENSE_REVERSED";
            case ExpenseReversalCancelled e -> "EXPENSE_REVERSAL_CANCELLED";
        };
        outbox.write(EXPENSE_TOPIC, key, toExpenseEvent(expense, eventType));

        /*
         * Connected clients are pushed every status change: review outcomes
         * and each step of a reversal. Creation and edits are not pushed, as
         * before. A switch rather than instanceof so that a new event has to
         * decide this too.
         */
        boolean pushToClients = switch (event) {
            case ExpenseCreated e -> false;
            case ExpenseUpdated e -> false;
            case ExpenseApproved e -> true;
            case ExpenseRejected e -> true;
            case ExpenseReversalStarted e -> true;
            case ExpenseReversed e -> true;
            case ExpenseReversalCancelled e -> true;
        };
        if (pushToClients) {
            outbox.write(WEBSOCKET_TOPIC, key, toWebSocketEvent(expense, eventType));
        }
    }

    private static ExpenseEvent toExpenseEvent(ExpenseEntity expense, String eventType) {
        List<ExpenseEvent.SplitDetail> splits = expense.getSplitDetails().stream()
                .map(s -> ExpenseEvent.SplitDetail.builder()
                        .memberId(s.getMemberId())
                        .amount(s.getAmount())
                        .build())
                .toList();

        return ExpenseEvent.builder()
                .expenseId(expense.getId())
                .householdId(expense.getHouseholdId())
                .status(expense.getStatus().name())
                .amount(expense.getAmount())
                .currency(expense.getCurrency())
                .category(expense.getCategory())
                .description(expense.getDescription())
                .method(expense.getMethod().name())
                .date(expense.getDate())
                .createdByMemberId(expense.getCreatedByMemberId())
                .splits(splits)
                .eventType(eventType)
                .build();
    }

    private static WebSocketEvent toWebSocketEvent(ExpenseEntity expense, String eventType) {
        String payload = "{\"expenseId\":" + expense.getId()
                + ",\"householdId\":" + expense.getHouseholdId()
                + ",\"status\":\"" + expense.getStatus().name()
                + "\",\"eventType\":\"" + eventType + "\"}";
        return WebSocketEvent.builder()
                .destination("/topic/households/" + expense.getHouseholdId() + "/expense")
                .payload(payload)
                .build();
    }
}
