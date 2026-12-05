package com.be9expensphie.expense.domain.event;

import java.time.Instant;

/*
 * An approved expense moved to REVERSING while settlement-service decides.
 *
 * Announces the change; it does not lock anything. The aggregate already
 * refuses edits, reviews and a second reversal while REVERSING.
 */
public record ExpenseReversalStarted(Long householdId, Instant occurredAt) implements ExpenseDomainEvent {
}
