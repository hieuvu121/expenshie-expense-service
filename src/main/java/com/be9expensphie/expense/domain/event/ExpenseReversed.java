package com.be9expensphie.expense.domain.event;

import java.time.Instant;

/*
 * The reversal went through: settlement-service had already voided the debts
 * before replying, so this follows that decision rather than asking for one.
 */
public record ExpenseReversed(Long householdId, Instant occurredAt) implements ExpenseDomainEvent {
}
