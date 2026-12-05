package com.be9expensphie.expense.domain.event;

import java.time.Instant;

/*
 * Something that happened to an Expense aggregate, as the domain sees it.
 *
 * Sealed so that whoever turns these into messages -- see
 * ExpenseDomainEventPublisher -- switches over them exhaustively: adding a
 * fifth event without handling it is a compile error, not a silently dropped
 * message.
 *
 * None of them carries the expense id. The id is IDENTITY-generated, so it is
 * still null when createExpense builds its events; the publisher reads it off
 * the saved aggregate instead.
 */
public sealed interface ExpenseDomainEvent
        permits ExpenseCreated, ExpenseUpdated, ExpenseApproved, ExpenseRejected,
                ExpenseReversalStarted, ExpenseReversed, ExpenseReversalCancelled {

    Long householdId();

    Instant occurredAt();
}
