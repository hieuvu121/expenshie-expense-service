package com.be9expensphie.expense.domain.event;

import java.time.Instant;

/* An admin refused a pending expense. */
public record ExpenseRejected(Long householdId, Instant occurredAt) implements ExpenseDomainEvent {
}
