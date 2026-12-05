package com.be9expensphie.expense.domain.event;

import java.time.Instant;

/*
 * The compensation: settlement-service refused, nothing was voided there, and
 * the expense is back to APPROVED.
 */
public record ExpenseReversalCancelled(Long householdId, Instant occurredAt) implements ExpenseDomainEvent {
}
